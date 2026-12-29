package dev.sonata.android.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import dev.sonata.android.discord.DiscordActivityType
import dev.sonata.android.discord.DiscordApplication
import dev.sonata.android.playback.EqDefaults
import dev.sonata.android.playback.EqualizerState
import dev.sonata.android.playback.migrateOrSanitizeBands
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Application UI language preference for Sonata Android.
 * Defaults to [SYSTEM], automatically following the Android device locale.
 */
enum class AppLanguage {
    SYSTEM,
    ENGLISH,
    TURKISH,
    RUSSIAN,
}

fun defaultLyricsTranslationLang(
    appLanguage: AppLanguage,
    deviceLocale: Locale = Locale.getDefault(),
): String = when (appLanguage) {
    AppLanguage.TURKISH -> "tr"
    AppLanguage.RUSSIAN -> "ru"
    AppLanguage.ENGLISH -> "en"
    AppLanguage.SYSTEM -> {
        val code = deviceLocale.language.lowercase(Locale.ROOT)
        when (code) {
            "tr", "ru", "es", "ja", "ko", "de", "fr", "pt", "it", "ar", "hi", "zh", "en" -> code
            else -> "en"
        }
    }
}

fun resolveEffectiveLanguageCode(
    appLanguage: AppLanguage,
    deviceLocale: Locale = Locale.getDefault(),
): String = when (appLanguage) {
    AppLanguage.TURKISH -> "tr"
    AppLanguage.RUSSIAN -> "ru"
    AppLanguage.ENGLISH -> "en"
    AppLanguage.SYSTEM -> when (deviceLocale.language.lowercase(Locale.ROOT)) {
        "tr" -> "tr"
        "ru" -> "ru"
        else -> "en"
    }
}

/**
 * Structural & aesthetic design theme family for Sonata Android (monochrome Basic theme).
 */
enum class DesignTheme {
    BASIC,
    CRIMSON_RELIQUARY,
    MATERIAL_3,
}

/**
 * Home-screen widget visual theme for Sonata Android.
 */
enum class WidgetTheme {
    ONE_UI,
    LIQUID_GLASS,
}

/**
 * Application color theme preference for Sonata Android.
 */
enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
}

/**
 * Full-screen Now Playing background rendering mode.
 */
enum class PlayerBackdropMode {
    ARTWORK_MESH,
    AMBIENT_WAVES,
    BLURRED_COVER,
}

/**
 * How Android Auto and media session lyrics are presented.
 */
enum class CarLyricsStyle {
    OFF,
    TEXT,
    LINES,
    KARAOKE,
}

/**
 * How long lyric lines are displayed in the Android Auto media title.
 */
enum class CarLyricsLines {
    ONE_LINE,
    WRAP_TWO,
}

/**
 * Configurable custom buttons exposed on Android Auto and media session controls.
 */
enum class CarSessionButton {
    LIKE,
    SHUFFLE,
    REPEAT,
    CAR_LYRICS,
    RADIO,
    DISLIKE,
    BACK_10,
    AHEAD_30,
    ;

    companion object {
        const val MAX_VISIBLE = 6
        val DEFAULT_ORDER: List<CarSessionButton> = listOf(LIKE, SHUFFLE, REPEAT, CAR_LYRICS, RADIO, DISLIKE)

        fun parseCsv(raw: String): List<CarSessionButton> {
            if (raw.isBlank()) return DEFAULT_ORDER
            val parsed = raw.split(',')
                .mapNotNull { token ->
                    val clean = token.trim().uppercase(Locale.ROOT)
                    entries.firstOrNull { it.name == clean }
                }
                .distinct()
            return parsed.ifEmpty { DEFAULT_ORDER }
        }

        fun toCsv(buttons: List<CarSessionButton>): String {
            val clean = buttons.distinct()
            return if (clean.isEmpty() || clean == DEFAULT_ORDER) "" else clean.joinToString(",") { it.name }
        }
    }
}

/**
 * Preferred maximum video resolution when switching Now Playing into Video mode.
 */
enum class VideoQualityPreference(
    val label: String,
    val maxHeight: Int?,
) {
    AUTO(label = "Auto", maxHeight = 1080),
    P1080(label = "1080p", maxHeight = 1080),
    P720(label = "720p", maxHeight = 720),
    P480(label = "480p", maxHeight = 480),
    P360(label = "360p", maxHeight = 360),
}

/**
 * Preferred video resolution when downloading tracks with companion music videos offline.
 */
enum class VideoDownloadQuality(
    val maxHeight: Int,
    val approxMbPerVideo: String,
) {
    P1080(maxHeight = 1080, approxMbPerVideo = "~45 MB / video"),
    P720(maxHeight = 720, approxMbPerVideo = "~22 MB / video"),
    P480(maxHeight = 480, approxMbPerVideo = "~12 MB / video"),
    P360(maxHeight = 360, approxMbPerVideo = "~7 MB / video"),
    ;

    fun toVideoQualityPreference(): VideoQualityPreference = when (this) {
        P1080 -> VideoQualityPreference.P1080
        P720 -> VideoQualityPreference.P720
        P480 -> VideoQualityPreference.P480
        P360 -> VideoQualityPreference.P360
    }
}

/**
 * Audio loudness normalization mode aligned across Desktop, TUI, and Android.
 */
enum class NormalizationMode(val id: String) {
    OFF("off"),
    REPLAYGAIN_TRACK("replaygain_track"),
    REPLAYGAIN_ALBUM("replaygain_album"),
    DYNAMIC("dynamic"),
    ;

    companion object {
        fun fromId(raw: String?, legacyEnabled: Boolean = false): NormalizationMode {
            val clean = raw?.trim()?.lowercase(Locale.ROOT)
            if (clean.isNullOrEmpty()) {
                return if (legacyEnabled) DYNAMIC else OFF
            }
            return when (clean) {
                "off" -> OFF
                "replaygain_track", "replaygaintrack" -> REPLAYGAIN_TRACK
                "replaygain_album", "replaygainalbum" -> REPLAYGAIN_ALBUM
                "dynamic" -> DYNAMIC
                else -> entries.firstOrNull { it.name.equals(clean, ignoreCase = true) }
                    ?: if (legacyEnabled) DYNAMIC else OFF
            }
        }
    }
}

/**
 * Preferred streaming audio quality tier.
 */
enum class AudioQualityTier {
    LOSSLESS,
    HIGH,
    MEDIUM,
    LOW,
}

/**
 * Preferred offline download quality tier, ordered from highest to lowest quality
 * with average per-song storage estimates (for a typical ~3.5-minute track).
 */
enum class DownloadQualityTier(
    val title: String,
    val detail: String,
    val approxMbPerSong: String,
    val maxBitrateKbps: Int,
) {
    LOSSLESS_FLAC(
        title = "Lossless FLAC (with extension support)",
        detail = "Lossless FLAC via enabled stream extensions, with fallback to highest built-in quality",
        approxMbPerSong = "~25–45 MB / song",
        maxBitrateKbps = 9216,
    ),
    HIGHEST(
        title = "Highest (320 kbps / Extreme)",
        detail = "Best available AAC 320 kbps or Extreme Opus",
        approxMbPerSong = "~8.5 MB / song",
        maxBitrateKbps = 320,
    ),
    HIGH(
        title = "High (160–256 kbps)",
        detail = "High-bitrate Opus / AAC",
        approxMbPerSong = "~5.5 MB / song",
        maxBitrateKbps = 256,
    ),
    STANDARD(
        title = "Standard (128 kbps)",
        detail = "Balanced audio quality and storage use",
        approxMbPerSong = "~3.6 MB / song",
        maxBitrateKbps = 128,
    ),
    LOW(
        title = "Data Saver (64 kbps)",
        detail = "Smallest file size for large offline libraries",
        approxMbPerSong = "~1.8 MB / song",
        maxBitrateKbps = 64,
    ),
}

/**
 * Target storage location for offline downloaded tracks.
 */
enum class DownloadStorageLocation(
    val title: String,
    val detail: String,
) {
    INTERNAL(
        title = "Internal Storage",
        detail = "App-private storage (hidden from other apps)",
    ),
    EXTERNAL(
        title = "External Storage",
        detail = "Shared Music/Sonata folder visible to file managers",
    ),
}

/**
 * Material 3 custom palette generation style (tonal chroma & harmony curve).
 */
enum class MaterialPaletteStyle {
    TONAL_SPOT,
    VIBRANT,
    EXPRESSIVE,
    NEUTRAL,
    MONOCHROME,
}

/**
 * User-created Material 3 custom color palette persisted in preferences & backups.
 */
@Immutable
data class CustomMaterialPalette(
    val id: String,
    val name: String,
    val seedArgb: Long,
    val secondaryArgb: Long = 0L,
    val tertiaryArgb: Long = 0L,
    val style: MaterialPaletteStyle = MaterialPaletteStyle.TONAL_SPOT,
)

/**
 * User-saved named 5-band equalizer preset.
 */
@Immutable
data class CustomEqPreset(
    val name: String,
    val bandsDb: List<Float>,
)

/**
 * Result of resolving automatic per-device equalizer settings for a connected output device.
 */
@Immutable
data class AutoEqResolution(
    val presetName: String,
    val bandsDb: List<Float>,
    val eqEnabled: Boolean,
)

/**
 * Synchronous key-value store abstraction backing [SonataPreferences], enabling
 * pure JVM unit testing without Android [Context] or [SharedPreferences].
 */
interface KeyValuePrefsStore {
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun getInt(key: String, defaultValue: Int): Int
    fun getLong(key: String, defaultValue: Long): Long
    fun getFloat(key: String, defaultValue: Float): Float
    fun getString(key: String, defaultValue: String?): String?
    fun contains(key: String): Boolean
    fun edit(block: Editor.() -> Unit)

    interface Editor {
        fun putBoolean(key: String, value: Boolean)
        fun putInt(key: String, value: Int)
        fun putLong(key: String, value: Long)
        fun putFloat(key: String, value: Float)
        fun putString(key: String, value: String?)
        fun remove(key: String)
    }
}

/**
 * [KeyValuePrefsStore] backed by Android [SharedPreferences] (initialized lazily on first access).
 */
internal class SharedPreferencesStore(
    private val prefsProvider: () -> SharedPreferences,
) : KeyValuePrefsStore {
    private val prefs: SharedPreferences by lazy(prefsProvider)

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun getInt(key: String, defaultValue: Int): Int =
        prefs.getInt(key, defaultValue)

    override fun getLong(key: String, defaultValue: Long): Long =
        prefs.getLong(key, defaultValue)

    override fun getFloat(key: String, defaultValue: Float): Float =
        prefs.getFloat(key, defaultValue)

    override fun getString(key: String, defaultValue: String?): String? =
        prefs.getString(key, defaultValue)

    override fun contains(key: String): Boolean = prefs.contains(key)

    override fun edit(block: KeyValuePrefsStore.Editor.() -> Unit) {
        val spEditor = prefs.edit()
        val adapter = object : KeyValuePrefsStore.Editor {
            override fun putBoolean(key: String, value: Boolean) {
                spEditor.putBoolean(key, value)
            }

            override fun putInt(key: String, value: Int) {
                spEditor.putInt(key, value)
            }

            override fun putLong(key: String, value: Long) {
                spEditor.putLong(key, value)
            }

            override fun putFloat(key: String, value: Float) {
                spEditor.putFloat(key, value)
            }

            override fun putString(key: String, value: String?) {
                spEditor.putString(key, value)
            }

            override fun remove(key: String) {
                spEditor.remove(key)
            }
        }
        adapter.block()
        spEditor.apply()
    }
}

/**
 * Pure JVM in-memory [KeyValuePrefsStore] for unit tests and delta-write verification.
 */
class InMemoryPrefsStore(
    initial: Map<String, Any?> = emptyMap(),
) : KeyValuePrefsStore {
    private val data = LinkedHashMap<String, Any?>(initial)
    private val _editHistory = mutableListOf<Set<String>>()

    val editHistory: List<Set<String>> get() = _editHistory.toList()

    fun snapshot(): Map<String, Any?> = LinkedHashMap(data)

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        (data[key] as? Boolean) ?: defaultValue

    override fun getInt(key: String, defaultValue: Int): Int =
        (data[key] as? Int) ?: defaultValue

    override fun getLong(key: String, defaultValue: Long): Long =
        (data[key] as? Long) ?: defaultValue

    override fun getFloat(key: String, defaultValue: Float): Float =
        (data[key] as? Float) ?: defaultValue

    override fun getString(key: String, defaultValue: String?): String? =
        (data[key] as? String) ?: defaultValue

    override fun contains(key: String): Boolean = data.containsKey(key)

    override fun edit(block: KeyValuePrefsStore.Editor.() -> Unit) {
        val pending = LinkedHashMap<String, Any?>()
        val removals = HashSet<String>()
        val touchedKeys = LinkedHashSet<String>()
        val editor = object : KeyValuePrefsStore.Editor {
            override fun putBoolean(key: String, value: Boolean) {
                removals.remove(key)
                pending[key] = value
                touchedKeys.add(key)
            }

            override fun putInt(key: String, value: Int) {
                removals.remove(key)
                pending[key] = value
                touchedKeys.add(key)
            }

            override fun putLong(key: String, value: Long) {
                removals.remove(key)
                pending[key] = value
                touchedKeys.add(key)
            }

            override fun putFloat(key: String, value: Float) {
                removals.remove(key)
                pending[key] = value
                touchedKeys.add(key)
            }

            override fun putString(key: String, value: String?) {
                removals.remove(key)
                pending[key] = value
                touchedKeys.add(key)
            }

            override fun remove(key: String) {
                pending.remove(key)
                removals.add(key)
                touchedKeys.add(key)
            }
        }
        editor.block()
        removals.forEach { data.remove(it) }
        pending.forEach { (k, v) ->
            if (v == null) data.remove(k) else data[k] = v
        }
        _editHistory.add(touchedKeys)
    }
}

/**
 * Immutable snapshot of all persisted user-facing preferences for Sonata Android.
 *
 * Contains no authentication tokens, cookies, or account secrets so it can be
 * safely serialized for settings backup and restore.
 */
@Immutable
data class SonataSettingsState(
    // Onboarding & Profile
    val onboardingCompleted: Boolean = false,
    val userDisplayName: String = "",

    // Language & Appearance
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    val designTheme: DesignTheme = DesignTheme.BASIC,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val widgetTheme: WidgetTheme = WidgetTheme.ONE_UI,
    val materialDynamicColor: Boolean = true,
    val materialCustomSeedArgb: Long = 0L,
    val materialCustomSecondaryArgb: Long = 0L,
    val materialCustomTertiaryArgb: Long = 0L,
    val materialPaletteStyle: MaterialPaletteStyle = MaterialPaletteStyle.TONAL_SPOT,
    val materialSavedPalettes: List<CustomMaterialPalette> = emptyList(),
    val materialActivePaletteId: String = "",
    val liquidGlassEnabled: Boolean = true,
    val glassPerformance: Boolean = false,
    val reduceDynamicBlur: Boolean = false,
    val reduceAnimation: Boolean = false,
    val animatedArtwork: Boolean = true,
    val animatedArtworkCellular: Boolean = true,
    val artworkTintedPages: Boolean = true,
    val fullScreenCoverArt: Boolean = true,
    val fullScreenDetailCover: Boolean = true,
    val showTotalDuration: Boolean = false,
    val hideLyricsPreview: Boolean = false,
    val playerBackdropMode: PlayerBackdropMode = PlayerBackdropMode.ARTWORK_MESH,
    val fpsLimit: Int = 120,

    // Content Preferences
    val hideRecents: Boolean = false,
    val hideTopPicks: Boolean = false,
    val hideHomeMoods: Boolean = false,
    val hideHomeVideos: Boolean = false,
    val squareVideoThumbnails: Boolean = false,

    // Playback & Audio
    val audioQuality: AudioQualityTier = AudioQualityTier.HIGH,
    val preferHighQuality: Boolean = true,
    val gaplessEnabled: Boolean = true,
    val crossfadeEnabled: Boolean = false,
    val crossfadeSeconds: Int = 4,
    val automixEnabled: Boolean = false,
    val clapEnabled: Boolean = true,
    val discoveryEnabled: Boolean = true,
    val hfAutoUpdateModels: Boolean = true,
    val normalizationMode: NormalizationMode = NormalizationMode.OFF,
    val skipSilenceEnabled: Boolean = false,
    val usbBitPerfectEnabled: Boolean = false,
    val sleepTimerFadeOut: Boolean = true,
    val playbackSpeed: Float = 1.0f,
    val eqEnabled: Boolean = false,
    val eqPreset: String = "Flat",
    val eqBandsDb: List<Float> = List(EqDefaults.BAND_COUNT) { 0f },
    val eqStateJson: String = "",
    val customEqPresets: List<CustomEqPreset> = emptyList(),
    val deviceAutoEqEnabled: Boolean = true,
    val deviceEqProfiles: Map<String, String> = emptyMap(),
    val autoplayEnabled: Boolean = true,
    val shuffleEnabled: Boolean = false,
    val shuffledPlaylistIds: Set<String> = emptySet(),
    val savedMixPlaylists: Map<String, String> = emptyMap(),
    val repeatMode: Int = 0,

    // Lyrics
    val lyricsBlurEnabled: Boolean = true,
    val lyricsTranslationEnabled: Boolean = false,
    val lyricsTranslationLang: String = SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO,
    val lyricsRomanizationEnabled: Boolean = false,
    val lyricsOffsetMs: Long = 0L,
    val prioritizeWordSync: Boolean = true,
    val lyricFontId: String = SonataPreferences.DEFAULT_LYRIC_FONT_ID,
    val lyricsProviderOrder: List<String> = SonataPreferences.DEFAULT_LYRICS_PROVIDER_ORDER,

    // Downloads
    val downloadQuality: DownloadQualityTier = DownloadQualityTier.HIGH,
    val downloadIncludeJioSaavn: Boolean = false,
    val downloadIncludeExtensions: Boolean = true,
    val autoDownloadPlayedFlac: Boolean = false,
    val autoUpgradeDownloadsToFlac: Boolean = false,
    val downloadStorageLocation: DownloadStorageLocation = DownloadStorageLocation.EXTERNAL,
    val downloadFolderRelativePath: String = "Music/Sonata",
    val downloadFolderTreeUri: String = "",
    val wifiOnlyDownloads: Boolean = true,
    val exportDownloads: Boolean = false,
    val autoDownloadLiked: Boolean = false,
    val downloadVideosIfAvailable: Boolean = false,
    val videoDownloadQuality: VideoDownloadQuality = VideoDownloadQuality.P720,
    val smartOfflineSyncEnabled: Boolean = false,
    val smartSyncPinnedPlaylists: Boolean = true,
    val smartSyncLikedSongs: Boolean = true,
    val smartSyncWifiOnly: Boolean = true,
    val smartSyncPersonalMixes: Boolean = false,
    val smartSyncRequireCharging: Boolean = false,
    val smartSyncStorageLimitGb: Int = DEFAULT_STORAGE_LIMIT_GB,
    val smartSyncIntervalHours: Int = DEFAULT_SMART_SYNC_INTERVAL_HOURS,
    val cacheLimitGb: Int = DEFAULT_CACHE_LIMIT_GB,
    val backgroundChargingAnalysisEnabled: Boolean = true,

    // Data & Privacy
    val anonymousUsageStatsEnabled: Boolean = true,

    // Miscellaneous
    val hideStatusBarInPlayer: Boolean = false,
    val hideSongStatus: Boolean = false,
    val stopMusicOnClose: Boolean = false,
    val showNerdStats: Boolean = false,

    // Modules & Sources
    val jioSaavnEnabled: Boolean = false,
    val personalOnlyMode: Boolean = false,
    val localMusicEnabled: Boolean = true,
    val excludeNonMusicAudio: Boolean = true,
    val localMusicMinDurationSecs: Int = 30,
    val localMusicFolders: Set<String> = emptySet(),
    val attributePersonalToYtm: Boolean = false,

    // Music Video Mode
    val suppressVideoAudioQualityWarning: Boolean = false,
    val videoQuality: VideoQualityPreference = VideoQualityPreference.AUTO,

    // Discord Rich Presence (non-secret configuration only; token lives in isolated private storage)
    val discordRpcEnabled: Boolean = false,
    val discordAppId: String = DiscordApplication.DEFAULT_APP_ID,
    val discordActivityType: DiscordActivityType = DiscordActivityType.LISTENING,
    val discordShowTimestamps: Boolean = true,
    val discordShowArtwork: Boolean = true,
    val discordShowButtons: Boolean = true,

    // Scrobbling (non-secret flags only; tokens/keys stay isolated)
    val lastFmEnabled: Boolean = false,
    val listenBrainzEnabled: Boolean = false,

    // Android Auto & Car Experience
    val carLyricsEnabled: Boolean = false,
    val carLyricsOnPhoneEnabled: Boolean = false,
    val carLyricsStyle: CarLyricsStyle = CarLyricsStyle.OFF,
    val carLyricsKeepTitle: Boolean = true,
    val carLyricsLines: CarLyricsLines = CarLyricsLines.WRAP_TWO,
    val carLyricsTranslationEnabled: Boolean = false,
    val carGridEnabled: Boolean = true,
    val carFoldersCsv: String = "",
    val carSessionButtonsCsv: String = "",
    val carHoldSeekEnabled: Boolean = false,
    val carHoldSeekSeconds: Int = 10,
    val carScreenOnEnabled: Boolean = false,
    val carDeviceKey: String = "",
    val carDeviceName: String = "",
) {
    /** Computed compatibility flag indicating whether any loudness normalization mode is active. */
    val loudnessNormEnabled: Boolean
        get() = normalizationMode != NormalizationMode.OFF

    fun resolvedDesignTheme(): DesignTheme = designTheme

    fun isDarkActive(systemDark: Boolean): Boolean = when (themeMode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> systemDark
    }

    fun usesExternalDownloadStorage(): Boolean =
        downloadStorageLocation == DownloadStorageLocation.EXTERNAL

    fun isStreamingEnabled(): Boolean = SonataPreferences.isStreamingEnabled(personalOnlyMode)

    fun effectiveLyricsTranslationLang(deviceLocale: Locale = Locale.getDefault()): String {
        val clean = lyricsTranslationLang.trim().lowercase(Locale.ROOT)
        return if (clean.isEmpty() || clean == SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO) {
            defaultLyricsTranslationLang(appLanguage, deviceLocale)
        } else {
            clean
        }
    }

    fun effectiveJioSaavnEnabled(): Boolean =
        SonataPreferences.effectiveJioSaavnEnabled(personalOnlyMode, jioSaavnEnabled)

    fun toAppearanceSlice(): SettingsAppearanceSlice = SettingsAppearanceSlice(
        onboardingCompleted = onboardingCompleted,
        userDisplayName = userDisplayName,
        appLanguage = appLanguage,
        designTheme = designTheme,
        themeMode = themeMode,
        widgetTheme = widgetTheme,
        materialDynamicColor = materialDynamicColor,
        materialCustomSeedArgb = materialCustomSeedArgb,
        materialCustomSecondaryArgb = materialCustomSecondaryArgb,
        materialCustomTertiaryArgb = materialCustomTertiaryArgb,
        materialPaletteStyle = materialPaletteStyle,
        materialSavedPalettes = materialSavedPalettes,
        materialActivePaletteId = materialActivePaletteId,
        liquidGlassEnabled = liquidGlassEnabled,
        glassPerformance = glassPerformance,
        reduceDynamicBlur = reduceDynamicBlur,
        reduceAnimation = reduceAnimation,
        animatedArtwork = animatedArtwork,
        animatedArtworkCellular = animatedArtworkCellular,
        artworkTintedPages = artworkTintedPages,
        fullScreenCoverArt = fullScreenCoverArt,
        fullScreenDetailCover = fullScreenDetailCover,
        showTotalDuration = showTotalDuration,
        hideLyricsPreview = hideLyricsPreview,
        playerBackdropMode = playerBackdropMode,
        fpsLimit = fpsLimit,
        lyricsBlurEnabled = lyricsBlurEnabled,
        lyricsTranslationEnabled = lyricsTranslationEnabled,
        lyricsTranslationLang = lyricsTranslationLang,
        lyricsRomanizationEnabled = lyricsRomanizationEnabled,
        lyricsOffsetMs = lyricsOffsetMs,
        prioritizeWordSync = prioritizeWordSync,
        lyricFontId = lyricFontId,
        lyricsProviderOrder = lyricsProviderOrder,
        hideStatusBarInPlayer = hideStatusBarInPlayer,
        hideSongStatus = hideSongStatus,
        showNerdStats = showNerdStats,
    )

    fun toPlaybackSlice(): SettingsPlaybackSlice = SettingsPlaybackSlice(
        audioQuality = audioQuality,
        preferHighQuality = preferHighQuality,
        gaplessEnabled = gaplessEnabled,
        crossfadeEnabled = crossfadeEnabled,
        crossfadeSeconds = crossfadeSeconds,
        automixEnabled = automixEnabled,
        clapEnabled = clapEnabled,
        discoveryEnabled = discoveryEnabled,
        hfAutoUpdateModels = hfAutoUpdateModels,
        normalizationMode = normalizationMode,
        skipSilenceEnabled = skipSilenceEnabled,
        usbBitPerfectEnabled = usbBitPerfectEnabled,
        sleepTimerFadeOut = sleepTimerFadeOut,
        playbackSpeed = playbackSpeed,
        eqEnabled = eqEnabled,
        eqPreset = eqPreset,
        eqBandsDb = eqBandsDb,
        eqStateJson = eqStateJson,
        customEqPresets = customEqPresets,
        deviceAutoEqEnabled = deviceAutoEqEnabled,
        deviceEqProfiles = deviceEqProfiles,
        autoplayEnabled = autoplayEnabled,
        shuffleEnabled = shuffleEnabled,
        shuffledPlaylistIds = shuffledPlaylistIds,
        repeatMode = repeatMode,
        stopMusicOnClose = stopMusicOnClose,
        suppressVideoAudioQualityWarning = suppressVideoAudioQualityWarning,
        videoQuality = videoQuality,
    )

    fun toDownloadsStorageSlice(): SettingsDownloadsStorageSlice = SettingsDownloadsStorageSlice(
        downloadQuality = downloadQuality,
        downloadIncludeJioSaavn = downloadIncludeJioSaavn,
        downloadIncludeExtensions = downloadIncludeExtensions,
        autoDownloadPlayedFlac = autoDownloadPlayedFlac,
        autoUpgradeDownloadsToFlac = autoUpgradeDownloadsToFlac,
        downloadStorageLocation = downloadStorageLocation,
        wifiOnlyDownloads = wifiOnlyDownloads,
        exportDownloads = exportDownloads,
        autoDownloadLiked = autoDownloadLiked,
        downloadVideosIfAvailable = downloadVideosIfAvailable,
        videoDownloadQuality = videoDownloadQuality,
        smartOfflineSyncEnabled = smartOfflineSyncEnabled,
        smartSyncPinnedPlaylists = smartSyncPinnedPlaylists,
        smartSyncLikedSongs = smartSyncLikedSongs,
        smartSyncWifiOnly = smartSyncWifiOnly,
        smartSyncPersonalMixes = smartSyncPersonalMixes,
        smartSyncRequireCharging = smartSyncRequireCharging,
        smartSyncStorageLimitGb = smartSyncStorageLimitGb,
        smartSyncIntervalHours = smartSyncIntervalHours,
        cacheLimitGb = cacheLimitGb,
        backgroundChargingAnalysisEnabled = backgroundChargingAnalysisEnabled,
    )

    fun toSourcesContentSlice(): SettingsSourcesContentSlice = SettingsSourcesContentSlice(
        personalOnlyMode = personalOnlyMode,
        jioSaavnEnabled = jioSaavnEnabled,
        localMusicEnabled = localMusicEnabled,
        excludeNonMusicAudio = excludeNonMusicAudio,
        localMusicMinDurationSecs = localMusicMinDurationSecs,
        localMusicFolders = localMusicFolders,
        attributePersonalToYtm = attributePersonalToYtm,
        hideRecents = hideRecents,
        hideTopPicks = hideTopPicks,
        hideHomeMoods = hideHomeMoods,
        hideHomeVideos = hideHomeVideos,
        squareVideoThumbnails = squareVideoThumbnails,
    )

    fun toEcosystemSlice(): SettingsEcosystemSlice = SettingsEcosystemSlice(
        anonymousUsageStatsEnabled = anonymousUsageStatsEnabled,
        discordRpcEnabled = discordRpcEnabled,
        discordAppId = discordAppId,
        discordActivityType = discordActivityType,
        discordShowTimestamps = discordShowTimestamps,
        discordShowArtwork = discordShowArtwork,
        discordShowButtons = discordShowButtons,
        lastFmEnabled = lastFmEnabled,
        listenBrainzEnabled = listenBrainzEnabled,
        carLyricsEnabled = carLyricsEnabled,
        carLyricsOnPhoneEnabled = carLyricsOnPhoneEnabled,
        carLyricsStyle = carLyricsStyle,
        carLyricsKeepTitle = carLyricsKeepTitle,
        carLyricsLines = carLyricsLines,
        carLyricsTranslationEnabled = carLyricsTranslationEnabled,
        carGridEnabled = carGridEnabled,
        carFoldersCsv = carFoldersCsv,
        carSessionButtonsCsv = carSessionButtonsCsv,
        carHoldSeekEnabled = carHoldSeekEnabled,
        carHoldSeekSeconds = carHoldSeekSeconds,
        carScreenOnEnabled = carScreenOnEnabled,
        carDeviceKey = carDeviceKey,
        carDeviceName = carDeviceName,
    )
}

fun SonataSettingsState.toEqualizerState(): EqualizerState {
    val cleanBands = migrateOrSanitizeBands(eqBandsDb)
    val decoded = EqualizerState.fromJsonString(eqStateJson)
    if (decoded != null) {
        val synced = if (decoded.bandsDb() != cleanBands) {
            decoded.withBandGains(cleanBands, eqPreset)
        } else {
            decoded.copy(activePresetName = eqPreset)
        }
        return synced.copy(enabled = eqEnabled).sanitized()
    }
    return EqualizerState(
        enabled = eqEnabled,
        activePresetName = eqPreset,
    ).withBandGains(cleanBands, eqPreset).sanitized()
}

fun SonataSettingsState.withEqualizerState(eq: EqualizerState): SonataSettingsState {
    val clean = eq.sanitized()
    return copy(
        eqEnabled = clean.enabled,
        eqPreset = clean.activePresetName,
        eqBandsDb = clean.bandsDb(),
        eqStateJson = clean.toJsonString(),
    )
}

/**
 * Declarative descriptor for a single persisted [SonataSettingsState] field.
 *
 * Drives store reads, delta writes, backup JSON export, and backup JSON import
 * from one authoritative definition so adding a setting touches a single place.
 */
internal interface SettingField<T> {
    val prefKey: String
    val backupKey: String
    val includeInBackup: Boolean
    fun get(state: SonataSettingsState): T
    fun set(state: SonataSettingsState, value: T): SonataSettingsState
    fun readFromStore(store: KeyValuePrefsStore, defaults: SonataSettingsState): T
    fun writeToStore(editor: KeyValuePrefsStore.Editor, value: T)
    fun readFromBackup(obj: JSONObject, defaults: SonataSettingsState): T
    fun writeToBackup(obj: JSONObject, value: T)
}

/**
 * Persistent preference store for Sonata Android backed by [KeyValuePrefsStore]
 * (defaults to Android [SharedPreferences] via the [Context] constructor, or an
 * in-memory store for pure JVM tests).
 *
 * Exposes a reactive [state] flow for Compose and playback services, atomic delta
 * updates, per-track lyric timing offsets, and secret-free JSON backup/restore.
 */
class SonataPreferences internal constructor(
    private val prefsStore: KeyValuePrefsStore,
    private val discordAuthStore: KeyValuePrefsStore,
    private val secretCipher: SecretCipher = AndroidKeyStoreSecretCipher,
    private val loadAsync: Boolean = false,
) {
    constructor(
        context: Context,
        secretCipher: SecretCipher = AndroidKeyStoreSecretCipher,
    ) : this(
        prefsStore = SharedPreferencesStore {
            (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        },
        discordAuthStore = SharedPreferencesStore {
            (context.applicationContext ?: context).getSharedPreferences(DISCORD_AUTH_PREFS_NAME, Context.MODE_PRIVATE)
        },
        secretCipher = secretCipher,
        loadAsync = true,
    )

    /** Secondary constructor for pure JVM tests using [InMemoryPrefsStore]. */
    constructor(
        prefsStore: KeyValuePrefsStore,
        discordAuthStore: KeyValuePrefsStore = InMemoryPrefsStore(),
        secretCipher: SecretCipher = AndroidKeyStoreSecretCipher,
    ) : this(
        prefsStore = prefsStore,
        discordAuthStore = discordAuthStore,
        secretCipher = secretCipher,
        loadAsync = false,
    )

    private val lock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var stateLoaded = false
    private var trackOffsetsCache: MutableMap<String, Long>? = null

    private val _state = MutableStateFlow(SonataSettingsState())
    val state: StateFlow<SonataSettingsState> = _state.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val _personalOnlyMode = MutableStateFlow(false)
    val personalOnlyMode: StateFlow<Boolean> = _personalOnlyMode.asStateFlow()

    private val _localMusicEnabled = MutableStateFlow(true)
    val localMusicEnabled: StateFlow<Boolean> = _localMusicEnabled.asStateFlow()

    private val _attributePersonalToYtm = MutableStateFlow(false)
    val attributePersonalToYtm: StateFlow<Boolean> = _attributePersonalToYtm.asStateFlow()

    private val _gaplessEnabled = MutableStateFlow(true)
    val gaplessEnabled: StateFlow<Boolean> = _gaplessEnabled.asStateFlow()

    private val _crossfadeSeconds = MutableStateFlow(0)
    val crossfadeSeconds: StateFlow<Int> = _crossfadeSeconds.asStateFlow()

    private val _automixEnabled = MutableStateFlow(false)
    val automixEnabled: StateFlow<Boolean> = _automixEnabled.asStateFlow()

    private val _lastFmEnabled = MutableStateFlow(false)
    val lastFmEnabled: StateFlow<Boolean> = _lastFmEnabled.asStateFlow()

    private val _listenBrainzEnabled = MutableStateFlow(false)
    val listenBrainzEnabled: StateFlow<Boolean> = _listenBrainzEnabled.asStateFlow()

    private val _discordToken = MutableStateFlow<String?>(null)
    val discordToken: StateFlow<String?> = _discordToken.asStateFlow()

    private val _discordIsOAuth = MutableStateFlow(false)
    val discordIsOAuth: StateFlow<Boolean> = _discordIsOAuth.asStateFlow()

    init {
        if (loadAsync) {
            ioScope.launch {
                ensureStateLoaded()
            }
        } else {
            ensureStateLoaded()
        }
    }

    private fun ensureStateLoaded() {
        if (stateLoaded) return
        synchronized(lock) {
            ensureStateLoadedLocked()
        }
    }

    /**
     * Ensures persisted preferences have been loaded from the backing store and returns the
     * current snapshot. Call from a background thread (e.g. `Dispatchers.IO`).
     */
    fun ensureLoadedState(): SonataSettingsState {
        ensureStateLoaded()
        return _state.value
    }

    private fun ensureStateLoadedLocked() {
        if (stateLoaded) return
        publishStateFlowsLocked(readState())
        _discordToken.value = readDiscordToken()
        _discordIsOAuth.value = discordAuthStore.getBoolean(KEY_DISCORD_IS_OAUTH, false)
        stateLoaded = true
        _isLoaded.value = true
    }

    private fun publishStateFlowsLocked(next: SonataSettingsState) {
        _state.value = next
        _personalOnlyMode.value = next.personalOnlyMode
        _localMusicEnabled.value = next.localMusicEnabled
        _attributePersonalToYtm.value = next.attributePersonalToYtm
        _gaplessEnabled.value = next.gaplessEnabled
        _crossfadeSeconds.value = if (next.crossfadeEnabled) {
            next.crossfadeSeconds.coerceIn(MIN_CROSSFADE_SEC, MAX_CROSSFADE_SEC)
        } else {
            0
        }
        _automixEnabled.value = next.automixEnabled
        dev.sonata.android.ui.i18n.updateCachedAppLanguage(next.appLanguage)
        _lastFmEnabled.value = next.lastFmEnabled
        _listenBrainzEnabled.value = next.listenBrainzEnabled
    }

    /**
     * Returns the privately stored Discord user token, or null if not signed in.
     * Never included in [exportBackupJson].
     */
    fun getDiscordToken(): String? {
        synchronized(lock) {
            ensureStateLoadedLocked()
            return _discordToken.value
        }
    }

    /**
     * Persists or clears the Discord user token in dedicated private storage off the calling thread.
     */
    fun setDiscordToken(token: String?) {
        val cleaned = DiscordApplication.sanitizeToken(token)
        synchronized(lock) {
            ensureStateLoadedLocked()
            _discordToken.value = cleaned
        }
        val persist = {
            val encrypted = if (cleaned == null) {
                null
            } else if (secretCipher === AndroidKeyStoreSecretCipher) {
                AndroidKeyStoreSecretCipher.encryptSafe(cleaned)
            } else {
                runCatching { secretCipher.encrypt(cleaned) }.getOrNull()
            }
            if (!(cleaned != null && encrypted == null)) {
                discordAuthStore.edit {
                    if (cleaned == null || encrypted == null) {
                        remove(KEY_DISCORD_AUTH_SECRET)
                    } else {
                        putString(KEY_DISCORD_AUTH_SECRET, encrypted)
                    }
                }
            }
        }
        if (loadAsync) {
            ioScope.launch { persist() }
        } else {
            persist()
        }
    }

    fun clearDiscordToken() {
        synchronized(lock) {
            ensureStateLoadedLocked()
            _discordToken.value = null
            _discordIsOAuth.value = false
        }
        val clear = {
            discordAuthStore.edit {
                remove(KEY_DISCORD_AUTH_SECRET)
                remove(KEY_DISCORD_REFRESH_SECRET)
                remove(KEY_DISCORD_EXPIRES_AT_SEC)
                remove(KEY_DISCORD_IS_OAUTH)
            }
        }
        if (loadAsync) {
            ioScope.launch { clear() }
        } else {
            clear()
        }
    }

    /**
     * Removes persisted Discord OAuth2 secrets after permanent rejection without clearing
     * in-memory state so the current UI stays in AuthFailed while the next cold start
     * does not replay dead credentials.
     */
    fun clearPersistedDiscordOAuthSecrets() {
        val clear = {
            discordAuthStore.edit {
                remove(KEY_DISCORD_AUTH_SECRET)
                remove(KEY_DISCORD_REFRESH_SECRET)
                remove(KEY_DISCORD_EXPIRES_AT_SEC)
                remove(KEY_DISCORD_IS_OAUTH)
            }
        }
        if (loadAsync) {
            ioScope.launch { clear() }
        } else {
            clear()
        }
    }

    fun isDiscordOAuthToken(): Boolean {
        synchronized(lock) {
            ensureStateLoadedLocked()
            return _discordIsOAuth.value
        }
    }

    fun getDiscordRefreshToken(): String? {
        val stored = discordAuthStore.getString(KEY_DISCORD_REFRESH_SECRET, null) ?: return null
        return if (secretCipher === AndroidKeyStoreSecretCipher) {
            when (val res = AndroidKeyStoreSecretCipher.decryptDetailed(stored)) {
                is AndroidKeyStoreSecretCipher.DecryptResult.Ok -> res.value.takeIf { it.isNotBlank() }
                else -> null
            }
        } else {
            secretCipher.decrypt(stored)?.takeIf { it.isNotBlank() }
        }
    }

    fun getDiscordTokenExpiresAtSec(): Long =
        discordAuthStore.getLong(KEY_DISCORD_EXPIRES_AT_SEC, 0L)

    fun saveDiscordOAuthSession(
        accessToken: String,
        refreshToken: String,
        expiresInSec: Long,
    ) {
        val cleanedAccess = DiscordApplication.sanitizeToken(accessToken) ?: return
        val expiresAtSec = if (expiresInSec > 0L) {
            (System.currentTimeMillis() / 1000L) + expiresInSec
        } else {
            0L
        }
        synchronized(lock) {
            ensureStateLoadedLocked()
            _discordToken.value = cleanedAccess
            _discordIsOAuth.value = true
        }
        val persist = {
            val encAccess = encryptDiscordSecret(cleanedAccess)
            val encRefresh = refreshToken.trim().takeIf { it.isNotEmpty() }?.let(::encryptDiscordSecret)
            if (encAccess != null) {
                discordAuthStore.edit {
                    putString(KEY_DISCORD_AUTH_SECRET, encAccess)
                    if (encRefresh != null) {
                        putString(KEY_DISCORD_REFRESH_SECRET, encRefresh)
                    } else {
                        remove(KEY_DISCORD_REFRESH_SECRET)
                    }
                    putLong(KEY_DISCORD_EXPIRES_AT_SEC, expiresAtSec)
                    putBoolean(KEY_DISCORD_IS_OAUTH, true)
                }
            }
        }
        if (loadAsync) {
            ioScope.launch { persist() }
        } else {
            persist()
        }
    }

    private fun encryptDiscordSecret(value: String): String? =
        if (secretCipher === AndroidKeyStoreSecretCipher) {
            AndroidKeyStoreSecretCipher.encryptSafe(value)
        } else {
            runCatching { secretCipher.encrypt(value) }.getOrNull()
        }

    fun hasDiscordToken(): Boolean = !getDiscordToken().isNullOrBlank()

    private fun readDiscordToken(): String? {
        val stored = discordAuthStore.getString(KEY_DISCORD_AUTH_SECRET, null) ?: return null
        val decrypted = if (secretCipher === AndroidKeyStoreSecretCipher) {
            when (val res = AndroidKeyStoreSecretCipher.decryptDetailed(stored)) {
                is AndroidKeyStoreSecretCipher.DecryptResult.Ok -> res.value
                is AndroidKeyStoreSecretCipher.DecryptResult.Empty -> return null
                is AndroidKeyStoreSecretCipher.DecryptResult.Failed -> {
                    when (val retry = AndroidKeyStoreSecretCipher.decryptDetailed(stored)) {
                        is AndroidKeyStoreSecretCipher.DecryptResult.Ok -> retry.value
                        else -> return null
                    }
                }
            }
        } else {
            secretCipher.decrypt(stored) ?: return null
        }
        val cleaned = DiscordApplication.sanitizeToken(decrypted) ?: return null
        if (!secretCipher.isEncrypted(stored)) {
            val encrypted = if (secretCipher === AndroidKeyStoreSecretCipher) {
                AndroidKeyStoreSecretCipher.encryptSafe(cleaned)
            } else {
                runCatching { secretCipher.encrypt(cleaned) }.getOrNull()
            }
            if (encrypted != null) {
                discordAuthStore.edit {
                    putString(KEY_DISCORD_AUTH_SECRET, encrypted)
                }
            }
        }
        return cleaned
    }

    /**
     * Applies [transform] to the current [SonataSettingsState], normalizes bounded values,
     * persists only changed fields atomically to the backing store, and publishes the updated state.
     */
    fun update(transform: (SonataSettingsState) -> SonataSettingsState) {
        synchronized(lock) {
            ensureStateLoadedLocked()
            val prev = _state.value
            val next = sanitize(transform(prev))
            if (next == prev) return
            writeState(prev = prev, next = next)
            publishStateFlowsLocked(next)
        }
    }

    /**
     * Toggles Personal Only Mode without mutating streaming module flags, cookies,
     * or audio/playback preferences so switching back restores the prior setup intact.
     */
    fun setPersonalOnlyMode(enabled: Boolean) {
        update { it.copy(personalOnlyMode = enabled) }
    }

    /**
     * Enables or disables local device audio library scanning.
     */
    fun setLocalMusicEnabled(enabled: Boolean) {
        update { it.copy(localMusicEnabled = enabled) }
    }

    /**
     * Enables or disables optional YouTube Music playback attribution for personal tracks.
     */
    fun setAttributePersonalToYtm(enabled: Boolean) {
        update { it.copy(attributePersonalToYtm = enabled) }
    }

    /**
     * Enables or disables gapless audio transitions across consecutive queued tracks.
     */
    fun setGaplessEnabled(enabled: Boolean) {
        update { it.copy(gaplessEnabled = enabled) }
    }

    /**
     * Sets effective crossfade duration in seconds (`0` disables crossfade; `1..12` enables it).
     */
    fun setCrossfadeSeconds(seconds: Int) {
        val clamped = seconds.coerceIn(0, MAX_CROSSFADE_SEC)
        update { current ->
            if (clamped == 0) {
                current.copy(crossfadeEnabled = false)
            } else {
                current.copy(crossfadeEnabled = true, crossfadeSeconds = clamped)
            }
        }
    }

    /**
     * Enables or disables Last.fm scrobbling.
     */
    fun setLastFmEnabled(enabled: Boolean) {
        update { it.copy(lastFmEnabled = enabled) }
    }

    /**
     * Enables or disables ListenBrainz scrobbling.
     */
    fun setListenBrainzEnabled(enabled: Boolean) {
        update { it.copy(listenBrainzEnabled = enabled) }
    }

    /**
     * Returns the saved per-track lyric timing offset in milliseconds for [videoId],
     * or `0L` if no custom offset has been set for that track.
     */
    fun getTrackLyricOffsetMs(videoId: String): Long {
        if (videoId.isBlank()) return 0L
        synchronized(lock) {
            return getOrLoadTrackOffsetsLocked()[videoId] ?: 0L
        }
    }

    /**
     * Saves a per-track lyric timing offset in milliseconds for [videoId].
     * Passing `0L` clears the track-specific override.
     */
    fun setTrackLyricOffsetMs(videoId: String, offsetMs: Long) {
        if (videoId.isBlank()) return
        val clamped = offsetMs.coerceIn(MIN_LYRIC_OFFSET_MS, MAX_LYRIC_OFFSET_MS)
        synchronized(lock) {
            val offsets = getOrLoadTrackOffsetsLocked()
            val prev = offsets[videoId] ?: 0L
            if (prev == clamped) return
            if (clamped == 0L) {
                offsets.remove(videoId)
            } else {
                offsets[videoId] = clamped
            }
            writeTrackOffsets(offsets)
        }
    }

    /**
     * Serializes all non-secret settings and per-track lyric offsets into a JSON string.
     */
    fun exportBackupJson(): String {
        val current: SonataSettingsState
        val offsets: Map<String, Long>
        synchronized(lock) {
            ensureStateLoadedLocked()
            current = _state.value
            offsets = HashMap(getOrLoadTrackOffsetsLocked())
        }
        return formatBackupJson(current, offsets)
    }

    /**
     * Restores settings and per-track lyric offsets from a JSON string created by
     * [exportBackupJson]. Returns `true` if the payload was valid and applied.
     */
    fun importBackupJson(json: String): Boolean {
        val (restored, restoredOffsets) = parseBackupJson(json) ?: return false
        synchronized(lock) {
            trackOffsetsCache = LinkedHashMap(restoredOffsets)
            writeState(prev = null, next = restored, trackOffsetsOverride = restoredOffsets)
            publishStateFlowsLocked(restored)
            stateLoaded = true
            _isLoaded.value = true
        }
        return true
    }

    private fun readState(): SonataSettingsState = readStateFromStore(prefsStore)

    private fun writeState(
        prev: SonataSettingsState?,
        next: SonataSettingsState,
        trackOffsetsOverride: Map<String, Long>? = null,
    ) {
        prefsStore.edit {
            for (field in SCHEMA_FIELDS) {
                @Suppress("UNCHECKED_CAST")
                val typed = field as SettingField<Any?>
                val nextVal = typed.get(next)
                if (prev == null || typed.get(prev) != nextVal) {
                    typed.writeToStore(this, nextVal)
                }
            }
            if (trackOffsetsOverride != null) {
                putString(KEY_TRACK_LYRIC_OFFSETS, encodeTrackOffsets(trackOffsetsOverride))
            }
        }
    }

    private fun getOrLoadTrackOffsetsLocked(): MutableMap<String, Long> {
        trackOffsetsCache?.let { return it }
        return LinkedHashMap(readTrackOffsets()).also { trackOffsetsCache = it }
    }

    private fun readTrackOffsets(): Map<String, Long> {
        val raw = prefsStore.getString(KEY_TRACK_LYRIC_OFFSETS, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val result = LinkedHashMap<String, Long>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val value = obj.optLong(id, 0L)
                if (id.isNotBlank() && value != 0L) {
                    result[id] = value.coerceIn(MIN_LYRIC_OFFSET_MS, MAX_LYRIC_OFFSET_MS)
                }
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun writeTrackOffsets(offsets: Map<String, Long>) {
        prefsStore.edit {
            putString(KEY_TRACK_LYRIC_OFFSETS, encodeTrackOffsets(offsets))
        }
    }

    companion object {
        private const val PREFS_NAME = "sonata_preferences"
        private const val DISCORD_AUTH_PREFS_NAME = "sonata_discord_auth"
        private const val KEY_DISCORD_AUTH_SECRET = "discord_session_credential"
        private const val KEY_DISCORD_REFRESH_SECRET = "discord_oauth_refresh"
        private const val KEY_DISCORD_EXPIRES_AT_SEC = "discord_oauth_expires_at_sec"
        private const val KEY_DISCORD_IS_OAUTH = "discord_is_oauth"

        private const val EQ_BAND_COUNT = EqDefaults.BAND_COUNT
        private const val MIN_EQ_DB = EqDefaults.MIN_DB
        private const val MAX_EQ_DB = EqDefaults.MAX_DB
        internal const val MAX_CUSTOM_EQ_PRESET_NAME_LENGTH = 48
        internal val BUILTIN_EQ_PRESET_CURVES: List<Pair<String, List<Float>>> =
            EqDefaults.BUILTIN_EQ_PRESETS
        private val RESERVED_EQ_PRESET_NAMES = EqDefaults.RESERVED_PRESET_NAMES
        private const val MIN_SPEED = 0.5f
        private const val MAX_SPEED = 2.0f
        private const val MIN_CROSSFADE_SEC = 1
        private const val MAX_CROSSFADE_SEC = 12
        private const val MIN_LYRIC_OFFSET_MS = -30_000L
        private const val MAX_LYRIC_OFFSET_MS = 30_000L
        private const val MAX_LOCAL_MIN_DURATION_SEC = 600
        internal const val DEFAULT_LYRIC_FONT_ID = "system"
        internal val DEFAULT_LYRICS_PROVIDER_ORDER: List<String> = listOf(
            "lrcred",
            "netease",
            "lrclib",
            "unison",
            "lrccx",
            "ttml",
            "lyricsplus",
            "betterlyrics",
            "kugou",
            "qqmusic",
            "megalobiz",
            "genius",
            "lyricsovh",
            "extension",
            "server",
            "ytmusic",
        )
        internal const val MAX_USER_DISPLAY_NAME_LENGTH = 48
        private const val MAX_LYRIC_FONT_ID_LENGTH = 64

        private const val BACKUP_APP_ID = "sonata"
        private const val BACKUP_SCHEMA_VERSION = 1
        private const val BACKUP_KEY_APP = "app"
        private const val BACKUP_KEY_SCHEMA = "schemaVersion"
        private const val BACKUP_KEY_EXPORTED_AT_MS = "exportedAtMs"
        private const val BACKUP_KEY_SETTINGS = "settings"
        private const val BACKUP_KEY_TRACK_OFFSETS = "trackLyricOffsets"

        const val LYRICS_TRANSLATION_LANG_AUTO = "auto"
        private const val KEY_LOUDNESS_NORM_ENABLED = "loudness_norm_enabled"
        private const val KEY_LYRICS_TRANSLATION_LANG_CUSTOM = "lyrics_translation_lang_custom"
        private const val KEY_EXPORT_DOWNLOADS = "export_downloads"
        private const val KEY_TRACK_LYRIC_OFFSETS = "track_lyric_offsets"

        private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T {
            if (raw.isNullOrBlank()) return fallback
            return runCatching { enumValueOf<T>(raw.trim().uppercase()) }.getOrDefault(fallback)
        }

        private fun boolField(
            key: String,
            get: (SonataSettingsState) -> Boolean,
            set: (SonataSettingsState, Boolean) -> SonataSettingsState,
        ): SettingField<Boolean> = object : SettingField<Boolean> {
            override val prefKey = key
            override val backupKey = key
            override val includeInBackup = true
            override fun get(state: SonataSettingsState) = get(state)
            override fun set(state: SonataSettingsState, value: Boolean) = set(state, value)
            override fun readFromStore(store: KeyValuePrefsStore, defaults: SonataSettingsState) =
                store.getBoolean(key, get(defaults))
            override fun writeToStore(editor: KeyValuePrefsStore.Editor, value: Boolean) =
                editor.putBoolean(key, value)
            override fun readFromBackup(obj: JSONObject, defaults: SonataSettingsState) =
                obj.optBoolean(key, get(defaults))
            override fun writeToBackup(obj: JSONObject, value: Boolean) {
                obj.put(key, value)
            }
        }

        private fun intField(
            key: String,
            get: (SonataSettingsState) -> Int,
            set: (SonataSettingsState, Int) -> SonataSettingsState,
            transform: (Int) -> Int = { it },
        ): SettingField<Int> = object : SettingField<Int> {
            override val prefKey = key
            override val backupKey = key
            override val includeInBackup = true
            override fun get(state: SonataSettingsState) = get(state)
            override fun set(state: SonataSettingsState, value: Int) = set(state, value)
            override fun readFromStore(store: KeyValuePrefsStore, defaults: SonataSettingsState) =
                transform(store.getInt(key, get(defaults)))
            override fun writeToStore(editor: KeyValuePrefsStore.Editor, value: Int) =
                editor.putInt(key, transform(value))
            override fun readFromBackup(obj: JSONObject, defaults: SonataSettingsState) =
                transform(obj.optInt(key, get(defaults)))
            override fun writeToBackup(obj: JSONObject, value: Int) {
                obj.put(key, transform(value))
            }
        }

        private fun longField(
            key: String,
            get: (SonataSettingsState) -> Long,
            set: (SonataSettingsState, Long) -> SonataSettingsState,
        ): SettingField<Long> = object : SettingField<Long> {
            override val prefKey = key
            override val backupKey = key
            override val includeInBackup = true
            override fun get(state: SonataSettingsState) = get(state)
            override fun set(state: SonataSettingsState, value: Long) = set(state, value)
            override fun readFromStore(store: KeyValuePrefsStore, defaults: SonataSettingsState) =
                store.getLong(key, get(defaults))
            override fun writeToStore(editor: KeyValuePrefsStore.Editor, value: Long) =
                editor.putLong(key, value)
            override fun readFromBackup(obj: JSONObject, defaults: SonataSettingsState) =
                obj.optLong(key, get(defaults))
            override fun writeToBackup(obj: JSONObject, value: Long) {
                obj.put(key, value)
            }
        }

        private fun floatField(
            key: String,
            get: (SonataSettingsState) -> Float,
            set: (SonataSettingsState, Float) -> SonataSettingsState,
        ): SettingField<Float> = object : SettingField<Float> {
            override val prefKey = key
            override val backupKey = key
            override val includeInBackup = true
            override fun get(state: SonataSettingsState) = get(state)
            override fun set(state: SonataSettingsState, value: Float) = set(state, value)
            override fun readFromStore(store: KeyValuePrefsStore, defaults: SonataSettingsState) =
                store.getFloat(key, get(defaults))
            override fun writeToStore(editor: KeyValuePrefsStore.Editor, value: Float) =
                editor.putFloat(key, value)
            override fun readFromBackup(obj: JSONObject, defaults: SonataSettingsState) =
                obj.optDouble(key, get(defaults).toDouble()).toFloat()
            override fun writeToBackup(obj: JSONObject, value: Float) {
                obj.put(key, value.toDouble())
            }
        }

        private fun stringField(
            key: String,
            get: (SonataSettingsState) -> String,
            set: (SonataSettingsState, String) -> SonataSettingsState,
            blankFallsBackToDefault: Boolean = false,
            defaultIfAbsentInStore: String? = null,
        ): SettingField<String> = object : SettingField<String> {
            override val prefKey = key
            override val backupKey = key
            override val includeInBackup = true
            override fun get(state: SonataSettingsState) = get(state)
            override fun set(state: SonataSettingsState, value: String) = set(state, value)
            override fun readFromStore(store: KeyValuePrefsStore, defaults: SonataSettingsState): String {
                val fallback = defaultIfAbsentInStore ?: get(defaults)
                val raw = store.getString(key, null)
                return if (blankFallsBackToDefault) {
                    raw?.takeIf { it.isNotBlank() } ?: fallback
                } else {
                    raw ?: fallback
                }
            }
            override fun writeToStore(editor: KeyValuePrefsStore.Editor, value: String) =
                editor.putString(key, value)
            override fun readFromBackup(obj: JSONObject, defaults: SonataSettingsState): String {
                val fallback = get(defaults)
                val raw = obj.optString(key, fallback)
                return if (blankFallsBackToDefault) raw.ifBlank { fallback } else raw
            }
            override fun writeToBackup(obj: JSONObject, value: String) {
                obj.put(key, value)
            }
        }

        private inline fun <reified E : Enum<E>> enumField(
            key: String,
            noinline get: (SonataSettingsState) -> E,
            noinline set: (SonataSettingsState, E) -> SonataSettingsState,
            noinline parser: (String?, E) -> E = { raw, fallback -> parseEnum(raw, fallback) },
            noinline fallbackFromStore: (KeyValuePrefsStore, SonataSettingsState) -> E = { _, d -> get(d) },
            noinline fallbackFromBackup: (JSONObject, SonataSettingsState) -> E = { _, d -> get(d) },
        ): SettingField<E> = object : SettingField<E> {
            override val prefKey = key
            override val backupKey = key
            override val includeInBackup = true
            override fun get(state: SonataSettingsState) = get(state)
            override fun set(state: SonataSettingsState, value: E) = set(state, value)
            override fun readFromStore(store: KeyValuePrefsStore, defaults: SonataSettingsState) =
                parser(store.getString(key, null), fallbackFromStore(store, defaults))
            override fun writeToStore(editor: KeyValuePrefsStore.Editor, value: E) =
                editor.putString(key, value.name)
            override fun readFromBackup(obj: JSONObject, defaults: SonataSettingsState) =
                parser(obj.optString(key), fallbackFromBackup(obj, defaults))
            override fun writeToBackup(obj: JSONObject, value: E) {
                obj.put(key, value.name)
            }
        }

        private fun <T> customField(
            key: String,
            get: (SonataSettingsState) -> T,
            set: (SonataSettingsState, T) -> SonataSettingsState,
            readStore: (KeyValuePrefsStore, SonataSettingsState) -> T,
            writeStore: (KeyValuePrefsStore.Editor, T) -> Unit,
            readBackup: (JSONObject, SonataSettingsState) -> T,
            writeBackup: (JSONObject, T) -> Unit,
        ): SettingField<T> = object : SettingField<T> {
            override val prefKey = key
            override val backupKey = key
            override val includeInBackup = true
            override fun get(state: SonataSettingsState) = get(state)
            override fun set(state: SonataSettingsState, value: T) = set(state, value)
            override fun readFromStore(store: KeyValuePrefsStore, defaults: SonataSettingsState) =
                readStore(store, defaults)
            override fun writeToStore(editor: KeyValuePrefsStore.Editor, value: T) =
                writeStore(editor, value)
            override fun readFromBackup(obj: JSONObject, defaults: SonataSettingsState) =
                readBackup(obj, defaults)
            override fun writeToBackup(obj: JSONObject, value: T) =
                writeBackup(obj, value)
        }

        /**
         * Single authoritative schema list driving [readStateFromStore], delta writes,
         * [formatBackupJson], and [parseBackupJson] for all 96 fields of [SonataSettingsState].
         */
        internal val SCHEMA_FIELDS: List<SettingField<*>> = listOf(
            // Onboarding & Profile
            boolField("onboarding_completed", { it.onboardingCompleted }, { s, v -> s.copy(onboardingCompleted = v) }),
            stringField("user_display_name", { it.userDisplayName }, { s, v -> s.copy(userDisplayName = v) }),

            // Language & Appearance
            enumField("app_language", { it.appLanguage }, { s, v -> s.copy(appLanguage = v) }),
            enumField("design_theme", { it.designTheme }, { s, v -> s.copy(designTheme = v) }),
            enumField("theme_mode", { it.themeMode }, { s, v -> s.copy(themeMode = v) }, parser = ::parseThemeMode),
            enumField("widget_theme", { it.widgetTheme }, { s, v -> s.copy(widgetTheme = v) }),
            boolField("material_dynamic_color", { it.materialDynamicColor }, { s, v -> s.copy(materialDynamicColor = v) }),
            longField("material_custom_seed_argb", { it.materialCustomSeedArgb }, { s, v -> s.copy(materialCustomSeedArgb = v) }),
            longField("material_custom_secondary_argb", { it.materialCustomSecondaryArgb }, { s, v -> s.copy(materialCustomSecondaryArgb = v) }),
            longField("material_custom_tertiary_argb", { it.materialCustomTertiaryArgb }, { s, v -> s.copy(materialCustomTertiaryArgb = v) }),
            enumField("material_palette_style", { it.materialPaletteStyle }, { s, v -> s.copy(materialPaletteStyle = v) }),
            stringField("material_active_palette_id", { it.materialActivePaletteId }, { s, v -> s.copy(materialActivePaletteId = v) }),
            customField(
                key = "material_saved_palettes",
                get = { it.materialSavedPalettes },
                set = { s, v -> s.copy(materialSavedPalettes = v) },
                readStore = { store, _ -> parseCustomMaterialPalettes(store.getString("material_saved_palettes", null)) },
                writeStore = { editor, v -> editor.putString("material_saved_palettes", encodeCustomMaterialPalettes(v)) },
                readBackup = { obj, _ -> parseCustomMaterialPalettes(obj.optJSONArray("material_saved_palettes")) },
                writeBackup = { obj, v -> obj.put("material_saved_palettes", encodeCustomMaterialPalettesJsonArray(v)) },
            ),
            boolField("liquid_glass_enabled", { it.liquidGlassEnabled }, { s, v -> s.copy(liquidGlassEnabled = v) }),
            boolField("glass_performance", { it.glassPerformance }, { s, v -> s.copy(glassPerformance = v) }),
            boolField("reduce_dynamic_blur", { it.reduceDynamicBlur }, { s, v -> s.copy(reduceDynamicBlur = v) }),
            boolField("reduce_animation", { it.reduceAnimation }, { s, v -> s.copy(reduceAnimation = v) }),
            boolField("animated_artwork", { it.animatedArtwork }, { s, v -> s.copy(animatedArtwork = v) }),
            boolField("animated_artwork_cellular", { it.animatedArtworkCellular }, { s, v -> s.copy(animatedArtworkCellular = v) }),
            boolField("artwork_tinted_pages", { it.artworkTintedPages }, { s, v -> s.copy(artworkTintedPages = v) }),
            boolField("full_screen_cover_art", { it.fullScreenCoverArt }, { s, v -> s.copy(fullScreenCoverArt = v) }),
            boolField("full_screen_detail_cover", { it.fullScreenDetailCover }, { s, v -> s.copy(fullScreenDetailCover = v) }),
            boolField("show_total_duration", { it.showTotalDuration }, { s, v -> s.copy(showTotalDuration = v) }),
            boolField("hide_lyrics_preview", { it.hideLyricsPreview }, { s, v -> s.copy(hideLyricsPreview = v) }),
            enumField("player_backdrop_mode", { it.playerBackdropMode }, { s, v -> s.copy(playerBackdropMode = v) }),
            intField("fps_limit", { it.fpsLimit }, { s, v -> s.copy(fpsLimit = v) }),

            // Content Preferences
            boolField("hide_recents", { it.hideRecents }, { s, v -> s.copy(hideRecents = v) }),
            boolField("hide_top_picks", { it.hideTopPicks }, { s, v -> s.copy(hideTopPicks = v) }),
            boolField("hide_home_moods", { it.hideHomeMoods }, { s, v -> s.copy(hideHomeMoods = v) }),
            boolField("hide_home_videos", { it.hideHomeVideos }, { s, v -> s.copy(hideHomeVideos = v) }),
            boolField("square_video_thumbnails", { it.squareVideoThumbnails }, { s, v -> s.copy(squareVideoThumbnails = v) }),

            // Playback & Audio
            enumField("audio_quality", { it.audioQuality }, { s, v -> s.copy(audioQuality = v) }),
            boolField("prefer_high_quality", { it.preferHighQuality }, { s, v -> s.copy(preferHighQuality = v) }),
            boolField("gapless_enabled", { it.gaplessEnabled }, { s, v -> s.copy(gaplessEnabled = v) }),
            boolField("crossfade_enabled", { it.crossfadeEnabled }, { s, v -> s.copy(crossfadeEnabled = v) }),
            intField("crossfade_seconds", { it.crossfadeSeconds }, { s, v -> s.copy(crossfadeSeconds = v) }),
            boolField("automix_enabled", { it.automixEnabled }, { s, v -> s.copy(automixEnabled = v) }),
            boolField("clap_enabled", { it.clapEnabled }, { s, v -> s.copy(clapEnabled = v) }),
            boolField("discovery_enabled", { it.discoveryEnabled }, { s, v -> s.copy(discoveryEnabled = v) }),
            boolField("hf_auto_update_models", { it.hfAutoUpdateModels }, { s, v -> s.copy(hfAutoUpdateModels = v) }),
            customField(
                key = "normalization_mode",
                get = { it.normalizationMode },
                set = { s, v -> s.copy(normalizationMode = v) },
                readStore = { store, _ ->
                    NormalizationMode.fromId(
                        raw = store.getString("normalization_mode", null),
                        legacyEnabled = store.getBoolean(KEY_LOUDNESS_NORM_ENABLED, false),
                    )
                },
                writeStore = { editor, v ->
                    editor.putString("normalization_mode", v.id)
                    editor.putBoolean(KEY_LOUDNESS_NORM_ENABLED, v != NormalizationMode.OFF)
                },
                readBackup = { obj, _ ->
                    NormalizationMode.fromId(
                        raw = obj.optString("normalization_mode", "").takeIf { it.isNotBlank() },
                        legacyEnabled = obj.optBoolean(KEY_LOUDNESS_NORM_ENABLED, false),
                    )
                },
                writeBackup = { obj, v ->
                    obj.put("normalization_mode", v.id)
                    obj.put(KEY_LOUDNESS_NORM_ENABLED, v != NormalizationMode.OFF)
                },
            ),
            boolField("skip_silence_enabled", { it.skipSilenceEnabled }, { s, v -> s.copy(skipSilenceEnabled = v) }),
            boolField("usb_bit_perfect_enabled", { it.usbBitPerfectEnabled }, { s, v -> s.copy(usbBitPerfectEnabled = v) }),
            boolField("sleep_timer_fade_out", { it.sleepTimerFadeOut }, { s, v -> s.copy(sleepTimerFadeOut = v) }),
            floatField("playback_speed", { it.playbackSpeed }, { s, v -> s.copy(playbackSpeed = v) }),
            boolField("eq_enabled", { it.eqEnabled }, { s, v -> s.copy(eqEnabled = v) }),
            stringField("eq_preset", { it.eqPreset }, { s, v -> s.copy(eqPreset = v) }, blankFallsBackToDefault = true),
            customField(
                key = "eq_bands_db",
                get = { it.eqBandsDb },
                set = { s, v -> s.copy(eqBandsDb = v) },
                readStore = { store, d -> parseBands(store.getString("eq_bands_db", null), d.eqBandsDb) },
                writeStore = { editor, v -> editor.putString("eq_bands_db", encodeBands(v)) },
                readBackup = { obj, d ->
                    obj.optJSONArray("eq_bands_db")?.let { array ->
                        List(array.length()) { index -> array.optDouble(index, 0.0).toFloat() }
                    } ?: d.eqBandsDb
                },
                writeBackup = { obj, v ->
                    obj.put("eq_bands_db", JSONArray().apply { v.forEach { put(it.toDouble()) } })
                },
            ),
            stringField("eq_state_json", { it.eqStateJson }, { s, v -> s.copy(eqStateJson = v) }, defaultIfAbsentInStore = ""),
            customField(
                key = "custom_eq_presets",
                get = { it.customEqPresets },
                set = { s, v -> s.copy(customEqPresets = v) },
                readStore = { store, _ -> parseCustomEqPresets(store.getString("custom_eq_presets", null)) },
                writeStore = { editor, v -> editor.putString("custom_eq_presets", encodeCustomEqPresets(v)) },
                readBackup = { obj, _ -> parseCustomEqPresets(obj.optJSONArray("custom_eq_presets")) },
                writeBackup = { obj, v -> obj.put("custom_eq_presets", encodeCustomEqPresetsJsonArray(v)) },
            ),
            boolField("device_auto_eq_enabled", { it.deviceAutoEqEnabled }, { s, v -> s.copy(deviceAutoEqEnabled = v) }),
            customField(
                key = "device_eq_profiles",
                get = { it.deviceEqProfiles },
                set = { s, v -> s.copy(deviceEqProfiles = v) },
                readStore = { store, _ -> parseDeviceEqProfiles(store.getString("device_eq_profiles", null)) },
                writeStore = { editor, v -> editor.putString("device_eq_profiles", encodeDeviceEqProfiles(v)) },
                readBackup = { obj, _ -> parseDeviceEqProfiles(obj.optJSONObject("device_eq_profiles")) },
                writeBackup = { obj, v -> obj.put("device_eq_profiles", encodeDeviceEqProfilesJsonObject(v)) },
            ),
            boolField("autoplay_enabled", { it.autoplayEnabled }, { s, v -> s.copy(autoplayEnabled = v) }),
            boolField("shuffle_enabled", { it.shuffleEnabled }, { s, v -> s.copy(shuffleEnabled = v) }),
            customField(
                key = "shuffled_playlist_ids",
                get = { it.shuffledPlaylistIds },
                set = { s, v -> s.copy(shuffledPlaylistIds = v) },
                readStore = { store, _ -> parseExactStringSet(store.getString("shuffled_playlist_ids", null)) },
                writeStore = { editor, v -> editor.putString("shuffled_playlist_ids", encodeExactStringSet(v)) },
                readBackup = { obj, _ -> parseExactStringSet(obj.optJSONArray("shuffled_playlist_ids")) },
                writeBackup = { obj, v -> obj.put("shuffled_playlist_ids", JSONArray().apply { v.forEach { put(it) } }) },
            ),
            customField(
                key = "saved_mix_playlists",
                get = { it.savedMixPlaylists },
                set = { s, v -> s.copy(savedMixPlaylists = v) },
                readStore = { store, _ -> parseDeviceEqProfiles(store.getString("saved_mix_playlists", null)) },
                writeStore = { editor, v -> editor.putString("saved_mix_playlists", encodeDeviceEqProfiles(v)) },
                readBackup = { obj, _ -> parseDeviceEqProfiles(obj.optJSONObject("saved_mix_playlists")) },
                writeBackup = { obj, v -> obj.put("saved_mix_playlists", encodeDeviceEqProfilesJsonObject(v)) },
            ),
            intField("repeat_mode", { it.repeatMode }, { s, v -> s.copy(repeatMode = v) }),

            // Lyrics
            boolField("lyrics_blur_enabled", { it.lyricsBlurEnabled }, { s, v -> s.copy(lyricsBlurEnabled = v) }),
            boolField("lyrics_translation_enabled", { it.lyricsTranslationEnabled }, { s, v -> s.copy(lyricsTranslationEnabled = v) }),
            customField(
                key = "lyrics_translation_lang",
                get = { it.lyricsTranslationLang },
                set = { s, v -> s.copy(lyricsTranslationLang = v) },
                readStore = { store, _ ->
                    val hasCustomLang = store.getBoolean(KEY_LYRICS_TRANSLATION_LANG_CUSTOM, false)
                    val stored = store.getString("lyrics_translation_lang", null)
                        ?.trim()
                        ?.lowercase(Locale.ROOT)
                    when {
                        stored.isNullOrEmpty() -> LYRICS_TRANSLATION_LANG_AUTO
                        !hasCustomLang && stored == "en" -> LYRICS_TRANSLATION_LANG_AUTO
                        else -> stored
                    }
                },
                writeStore = { editor, v ->
                    editor.putString("lyrics_translation_lang", v)
                    editor.putBoolean(KEY_LYRICS_TRANSLATION_LANG_CUSTOM, v != LYRICS_TRANSLATION_LANG_AUTO)
                },
                readBackup = { obj, d ->
                    obj.optString("lyrics_translation_lang", d.lyricsTranslationLang)
                        .ifBlank { d.lyricsTranslationLang }
                },
                writeBackup = { obj, v -> obj.put("lyrics_translation_lang", v) },
            ),
            boolField("lyrics_romanization_enabled", { it.lyricsRomanizationEnabled }, { s, v -> s.copy(lyricsRomanizationEnabled = v) }),
            longField("lyrics_offset_ms", { it.lyricsOffsetMs }, { s, v -> s.copy(lyricsOffsetMs = v) }),
            boolField("prioritize_word_sync", { it.prioritizeWordSync }, { s, v -> s.copy(prioritizeWordSync = v) }),
            stringField("lyric_font_id", { it.lyricFontId }, { s, v -> s.copy(lyricFontId = v) }, blankFallsBackToDefault = true),
            customField(
                key = "lyrics_provider_order",
                get = { it.lyricsProviderOrder },
                set = { s, v -> s.copy(lyricsProviderOrder = v) },
                readStore = { store, _ -> parseLyricsProviderOrder(store.getString("lyrics_provider_order", null)) },
                writeStore = { editor, v -> editor.putString("lyrics_provider_order", encodeLyricsProviderOrder(v)) },
                readBackup = { obj, _ -> parseLyricsProviderOrderJsonArray(obj.optJSONArray("lyrics_provider_order")) },
                writeBackup = { obj, v ->
                    obj.put("lyrics_provider_order", JSONArray().apply { sanitizeLyricsProviderOrder(v).forEach { put(it) } })
                },
            ),

            // Downloads
            enumField("download_quality", { it.downloadQuality }, { s, v -> s.copy(downloadQuality = v) }),
            boolField("download_include_jiosaavn", { it.downloadIncludeJioSaavn }, { s, v -> s.copy(downloadIncludeJioSaavn = v) }),
            boolField("download_include_extensions", { it.downloadIncludeExtensions }, { s, v -> s.copy(downloadIncludeExtensions = v) }),
            boolField("auto_download_played_flac", { it.autoDownloadPlayedFlac }, { s, v -> s.copy(autoDownloadPlayedFlac = v) }),
            boolField("auto_upgrade_downloads_to_flac", { it.autoUpgradeDownloadsToFlac }, { s, v -> s.copy(autoUpgradeDownloadsToFlac = v) }),
            enumField(
                key = "download_storage_location",
                get = { it.downloadStorageLocation },
                set = { s, v -> s.copy(downloadStorageLocation = v) },
                fallbackFromStore = { store, d ->
                    if (store.getBoolean(KEY_EXPORT_DOWNLOADS, d.exportDownloads)) {
                        DownloadStorageLocation.EXTERNAL
                    } else {
                        d.downloadStorageLocation
                    }
                },
                fallbackFromBackup = { obj, d ->
                    if (obj.optBoolean(KEY_EXPORT_DOWNLOADS, d.exportDownloads)) {
                        DownloadStorageLocation.EXTERNAL
                    } else {
                        d.downloadStorageLocation
                    }
                },
            ),
            stringField(
                "download_folder_relative_path",
                { it.downloadFolderRelativePath },
                { s, v -> s.copy(downloadFolderRelativePath = v) },
                blankFallsBackToDefault = true,
            ),
            stringField(
                "download_folder_tree_uri",
                { it.downloadFolderTreeUri },
                { s, v -> s.copy(downloadFolderTreeUri = v) },
            ),
            boolField("wifi_only_downloads", { it.wifiOnlyDownloads }, { s, v -> s.copy(wifiOnlyDownloads = v) }),
            boolField(KEY_EXPORT_DOWNLOADS, { it.exportDownloads }, { s, v -> s.copy(exportDownloads = v) }),
            boolField("auto_download_liked", { it.autoDownloadLiked }, { s, v -> s.copy(autoDownloadLiked = v) }),
            boolField("download_videos_if_available", { it.downloadVideosIfAvailable }, { s, v -> s.copy(downloadVideosIfAvailable = v) }),
            enumField("video_download_quality", { it.videoDownloadQuality }, { s, v -> s.copy(videoDownloadQuality = v) }),
            boolField("smart_offline_sync_enabled", { it.smartOfflineSyncEnabled }, { s, v -> s.copy(smartOfflineSyncEnabled = v) }),
            boolField("smart_sync_pinned_playlists", { it.smartSyncPinnedPlaylists }, { s, v -> s.copy(smartSyncPinnedPlaylists = v) }),
            boolField("smart_sync_liked_songs", { it.smartSyncLikedSongs }, { s, v -> s.copy(smartSyncLikedSongs = v) }),
            boolField("smart_sync_wifi_only", { it.smartSyncWifiOnly }, { s, v -> s.copy(smartSyncWifiOnly = v) }),
            boolField("smart_sync_personal_mixes", { it.smartSyncPersonalMixes }, { s, v -> s.copy(smartSyncPersonalMixes = v) }),
            boolField("smart_sync_require_charging", { it.smartSyncRequireCharging }, { s, v -> s.copy(smartSyncRequireCharging = v) }),
            intField(
                key = "smart_sync_storage_limit_gb",
                get = { it.smartSyncStorageLimitGb },
                set = { s, v -> s.copy(smartSyncStorageLimitGb = v) },
                transform = { it.coerceIn(MIN_STORAGE_LIMIT_GB, MAX_STORAGE_LIMIT_GB) },
            ),
            intField(
                key = "smart_sync_interval_hours",
                get = { it.smartSyncIntervalHours },
                set = { s, v -> s.copy(smartSyncIntervalHours = v) },
                transform = ::sanitizeSmartSyncIntervalHours,
            ),
            intField(
                key = "cache_limit_gb",
                get = { it.cacheLimitGb },
                set = { s, v -> s.copy(cacheLimitGb = v) },
                transform = ::sanitizeCacheLimitGb,
            ),
            boolField(
                "background_charging_analysis_enabled",
                { it.backgroundChargingAnalysisEnabled },
                { s, v -> s.copy(backgroundChargingAnalysisEnabled = v) },
            ),

            // Data & Privacy
            boolField("anonymous_usage_stats_enabled", { it.anonymousUsageStatsEnabled }, { s, v -> s.copy(anonymousUsageStatsEnabled = v) }),

            // Miscellaneous
            boolField("hide_status_bar_in_player", { it.hideStatusBarInPlayer }, { s, v -> s.copy(hideStatusBarInPlayer = v) }),
            boolField("hide_song_status", { it.hideSongStatus }, { s, v -> s.copy(hideSongStatus = v) }),
            boolField("stop_music_on_close", { it.stopMusicOnClose }, { s, v -> s.copy(stopMusicOnClose = v) }),
            boolField("show_nerd_stats", { it.showNerdStats }, { s, v -> s.copy(showNerdStats = v) }),

            // Modules & Sources
            boolField("jiosaavn_enabled", { it.jioSaavnEnabled }, { s, v -> s.copy(jioSaavnEnabled = v) }),
            boolField("personal_only_mode", { it.personalOnlyMode }, { s, v -> s.copy(personalOnlyMode = v) }),
            boolField("local_music_enabled", { it.localMusicEnabled }, { s, v -> s.copy(localMusicEnabled = v) }),
            boolField("exclude_non_music_audio", { it.excludeNonMusicAudio }, { s, v -> s.copy(excludeNonMusicAudio = v) }),
            intField("local_music_min_duration_secs", { it.localMusicMinDurationSecs }, { s, v -> s.copy(localMusicMinDurationSecs = v) }),
            customField(
                key = "local_music_folders",
                get = { it.localMusicFolders },
                set = { s, v -> s.copy(localMusicFolders = v) },
                readStore = { store, _ -> parseStringSet(store.getString("local_music_folders", null)) },
                writeStore = { editor, v -> editor.putString("local_music_folders", encodeStringSet(v)) },
                readBackup = { obj, _ -> parseStringSet(obj.optJSONArray("local_music_folders")) },
                writeBackup = { obj, v -> obj.put("local_music_folders", JSONArray().apply { v.forEach { put(it) } }) },
            ),
            boolField("attribute_personal_to_ytm", { it.attributePersonalToYtm }, { s, v -> s.copy(attributePersonalToYtm = v) }),

            // Music Video Mode
            boolField("suppress_video_audio_warning", { it.suppressVideoAudioQualityWarning }, { s, v -> s.copy(suppressVideoAudioQualityWarning = v) }),
            enumField("video_quality", { it.videoQuality }, { s, v -> s.copy(videoQuality = v) }),

            // Discord Rich Presence
            boolField("discord_rpc_enabled", { it.discordRpcEnabled }, { s, v -> s.copy(discordRpcEnabled = v) }),
            customField(
                key = "discord_app_id",
                get = { it.discordAppId },
                set = { s, v -> s.copy(discordAppId = v) },
                readStore = { _, _ -> DiscordApplication.DEFAULT_APP_ID },
                writeStore = { editor, _ -> editor.putString("discord_app_id", DiscordApplication.DEFAULT_APP_ID) },
                readBackup = { _, _ -> DiscordApplication.DEFAULT_APP_ID },
                writeBackup = { obj, _ -> obj.put("discord_app_id", DiscordApplication.DEFAULT_APP_ID) },
            ),
            enumField("discord_activity_type", { it.discordActivityType }, { s, v -> s.copy(discordActivityType = v) }),
            boolField("discord_show_timestamps", { it.discordShowTimestamps }, { s, _ -> s.copy(discordShowTimestamps = true) }),
            boolField("discord_show_artwork", { it.discordShowArtwork }, { s, _ -> s.copy(discordShowArtwork = true) }),
            boolField("discord_show_buttons", { it.discordShowButtons }, { s, _ -> s.copy(discordShowButtons = true) }),

            // Scrobbling
            boolField("lastfm_enabled", { it.lastFmEnabled }, { s, v -> s.copy(lastFmEnabled = v) }),
            boolField("listenbrainz_enabled", { it.listenBrainzEnabled }, { s, v -> s.copy(listenBrainzEnabled = v) }),

            // Android Auto & Car Experience
            boolField("car_lyrics_enabled", { it.carLyricsEnabled }, { s, v -> s.copy(carLyricsEnabled = v) }),
            boolField("car_lyrics_on_phone_enabled", { it.carLyricsOnPhoneEnabled }, { s, v -> s.copy(carLyricsOnPhoneEnabled = v) }),
            enumField("car_lyrics_style", { it.carLyricsStyle }, { s, v -> s.copy(carLyricsStyle = v) }),
            boolField("car_lyrics_keep_title", { it.carLyricsKeepTitle }, { s, v -> s.copy(carLyricsKeepTitle = v) }),
            enumField("car_lyrics_lines", { it.carLyricsLines }, { s, v -> s.copy(carLyricsLines = v) }),
            boolField("car_lyrics_translation_enabled", { it.carLyricsTranslationEnabled }, { s, v -> s.copy(carLyricsTranslationEnabled = v) }),
            boolField("car_grid_enabled", { it.carGridEnabled }, { s, v -> s.copy(carGridEnabled = v) }),
            stringField("car_folders_csv", { it.carFoldersCsv }, { s, v -> s.copy(carFoldersCsv = v) }),
            stringField("car_session_buttons_csv", { it.carSessionButtonsCsv }, { s, v -> s.copy(carSessionButtonsCsv = v) }),
            boolField("car_hold_seek_enabled", { it.carHoldSeekEnabled }, { s, v -> s.copy(carHoldSeekEnabled = v) }),
            intField("car_hold_seek_seconds", { it.carHoldSeekSeconds }, { s, v -> s.copy(carHoldSeekSeconds = v) }),
            boolField("car_screen_on_enabled", { it.carScreenOnEnabled }, { s, v -> s.copy(carScreenOnEnabled = v) }),
            stringField("car_device_key", { it.carDeviceKey }, { s, v -> s.copy(carDeviceKey = v) }),
            stringField("car_device_name", { it.carDeviceName }, { s, v -> s.copy(carDeviceName = v) }),
        )

        @Suppress("UNCHECKED_CAST")
        internal fun readStateFromStore(store: KeyValuePrefsStore): SonataSettingsState {
            val defaults = SonataSettingsState()
            var state = defaults
            for (field in SCHEMA_FIELDS) {
                val typed = field as SettingField<Any?>
                state = typed.set(state, typed.readFromStore(store, defaults))
            }
            return sanitize(state)
        }

        @Suppress("UNCHECKED_CAST")
        internal fun parseBackupJson(json: String): Pair<SonataSettingsState, Map<String, Long>>? {
            return runCatching {
                val root = JSONObject(json)
                if (root.optString(BACKUP_KEY_APP) != BACKUP_APP_ID) return null
                val schema = root.optInt(BACKUP_KEY_SCHEMA, -1)
                if (schema !in 1..BACKUP_SCHEMA_VERSION) return null

                val settingsObj = root.optJSONObject(BACKUP_KEY_SETTINGS) ?: return null
                val defaults = SonataSettingsState()
                var state = defaults
                for (field in SCHEMA_FIELDS) {
                    if (!field.includeInBackup) continue
                    val typed = field as SettingField<Any?>
                    state = typed.set(state, typed.readFromBackup(settingsObj, defaults))
                }
                val restored = sanitize(state)

                val restoredOffsets = mutableMapOf<String, Long>()
                root.optJSONObject(BACKUP_KEY_TRACK_OFFSETS)?.let { offsetsObj ->
                    val keys = offsetsObj.keys()
                    while (keys.hasNext()) {
                        val trackId = keys.next()
                        if (trackId.isNotBlank()) {
                            val value = offsetsObj.optLong(trackId, 0L)
                                .coerceIn(MIN_LYRIC_OFFSET_MS, MAX_LYRIC_OFFSET_MS)
                            if (value != 0L) {
                                restoredOffsets[trackId] = value
                            }
                        }
                    }
                }

                restored to restoredOffsets
            }.getOrNull()
        }

        @Suppress("UNCHECKED_CAST")
        internal fun formatBackupJson(
            current: SonataSettingsState,
            offsets: Map<String, Long>,
            exportedAtMs: Long = System.currentTimeMillis(),
        ): String {
            val settingsObj = JSONObject().apply {
                for (field in SCHEMA_FIELDS) {
                    if (!field.includeInBackup) continue
                    val typed = field as SettingField<Any?>
                    typed.writeToBackup(this, typed.get(current))
                }
            }

            val offsetsObj = JSONObject().apply {
                offsets.forEach { (id, offset) -> put(id, offset) }
            }

            val root = JSONObject().apply {
                put(BACKUP_KEY_APP, BACKUP_APP_ID)
                put(BACKUP_KEY_SCHEMA, BACKUP_SCHEMA_VERSION)
                put(BACKUP_KEY_EXPORTED_AT_MS, exportedAtMs)
                put(BACKUP_KEY_SETTINGS, settingsObj)
                put(BACKUP_KEY_TRACK_OFFSETS, offsetsObj)
            }
            return root.toString(2)
        }

        /**
         * Returns `true` when online streaming sources (YouTube Music, JioSaavn) are active.
         */
        fun isStreamingEnabled(personalOnly: Boolean): Boolean = !personalOnly

        /**
         * Returns the effective JioSaavn state without mutating the underlying persisted flag.
         */
        fun effectiveJioSaavnEnabled(
            personalOnly: Boolean,
            jioSaavnEnabled: Boolean,
        ): Boolean = !personalOnly && jioSaavnEnabled

        internal fun encodeTrackOffsets(offsets: Map<String, Long>): String {
            val obj = JSONObject()
            offsets.forEach { (id, offset) ->
                if (id.isNotBlank() && offset != 0L) {
                    obj.put(id, offset.coerceIn(MIN_LYRIC_OFFSET_MS, MAX_LYRIC_OFFSET_MS))
                }
            }
            return obj.toString()
        }

        internal fun sanitize(state: SonataSettingsState): SonataSettingsState {
            val normalizedBands = sanitizeEqBands(state.eqBandsDb)
            val normalizedCustomPresets = sanitizeCustomEqPresets(state.customEqPresets)
            val customState = state.copy(customEqPresets = normalizedCustomPresets)
            val normalizedDeviceProfiles = LinkedHashMap<String, String>()
            state.deviceEqProfiles.forEach { (rawDevice, rawPreset) ->
                val cleanDevice = rawDevice.trim()
                if (cleanDevice.isNotEmpty()) {
                    val canonical = canonicalEqPresetName(customState, rawPreset)
                    if (canonical != null) {
                        normalizedDeviceProfiles[cleanDevice] = canonical
                    }
                }
            }
            val trimmedPreset = state.eqPreset.trim()
            val normalizedEqPreset = when {
                trimmedPreset.isEmpty() -> "Flat"
                trimmedPreset.equals("Custom", ignoreCase = true) -> "Custom"
                else -> canonicalEqPresetName(customState, trimmedPreset) ?: trimmedPreset
            }
            val normalizedEqStateJson = if (state.eqStateJson.isNotBlank()) {
                EqualizerState.fromJsonString(state.eqStateJson)
                    ?.sanitized()
                    ?.toJsonString()
                    .orEmpty()
            } else {
                ""
            }
            val normalizedSpeed = if (state.playbackSpeed.isFinite()) {
                state.playbackSpeed.coerceIn(MIN_SPEED, MAX_SPEED)
            } else {
                1.0f
            }
            val normalizedFps = when {
                state.fpsLimit <= 60 -> 60
                state.fpsLimit <= 90 -> 90
                else -> 120
            }
            return state.copy(
                userDisplayName = normalizeUserDisplayName(state.userDisplayName),
                fpsLimit = normalizedFps,
                crossfadeSeconds = state.crossfadeSeconds.coerceIn(MIN_CROSSFADE_SEC, MAX_CROSSFADE_SEC),
                playbackSpeed = normalizedSpeed,
                eqPreset = normalizedEqPreset,
                eqBandsDb = normalizedBands,
                eqStateJson = normalizedEqStateJson,
                customEqPresets = normalizedCustomPresets,
                deviceEqProfiles = normalizedDeviceProfiles,
                repeatMode = state.repeatMode.coerceIn(0, 2),
                lyricsTranslationLang = state.lyricsTranslationLang.trim().lowercase().ifEmpty { LYRICS_TRANSLATION_LANG_AUTO },
                lyricsOffsetMs = state.lyricsOffsetMs.coerceIn(MIN_LYRIC_OFFSET_MS, MAX_LYRIC_OFFSET_MS),
                lyricFontId = normalizeLyricFontId(state.lyricFontId),
                localMusicMinDurationSecs = state.localMusicMinDurationSecs.coerceIn(0, MAX_LOCAL_MIN_DURATION_SEC),
                localMusicFolders = normalizeLocalMusicFolders(state.localMusicFolders),
                smartSyncStorageLimitGb = state.smartSyncStorageLimitGb.coerceIn(
                    MIN_STORAGE_LIMIT_GB,
                    MAX_STORAGE_LIMIT_GB,
                ),
                smartSyncIntervalHours = sanitizeSmartSyncIntervalHours(state.smartSyncIntervalHours),
                discordAppId = DiscordApplication.DEFAULT_APP_ID,
                discordActivityType = DiscordActivityType.LISTENING,
                discordShowTimestamps = true,
                discordShowArtwork = true,
                discordShowButtons = true,
                carFoldersCsv = state.carFoldersCsv.trim(),
                carSessionButtonsCsv = CarSessionButton.toCsv(CarSessionButton.parseCsv(state.carSessionButtonsCsv)),
                carHoldSeekSeconds = state.carHoldSeekSeconds.coerceIn(5, 60),
                carDeviceKey = state.carDeviceKey.trim(),
                carDeviceName = state.carDeviceName.trim(),
            )
        }

        internal fun normalizeLocalMusicFolders(folders: Set<String>): Set<String> {
            val seen = LinkedHashMap<String, String>()
            folders.forEach { raw ->
                val clean = raw.trim().replace('\\', '/').replace(Regex("/+"), "/").trim('/')
                if (clean.isNotEmpty()) {
                    seen.putIfAbsent(clean.lowercase(), clean)
                }
            }
            return seen.values.sortedBy { it.lowercase() }.toSet()
        }

        internal fun encodeStringSet(values: Set<String>): String =
            JSONArray().apply { normalizeLocalMusicFolders(values).forEach { put(it) } }.toString()

        internal fun encodeExactStringSet(values: Set<String>): String =
            JSONArray().apply {
                values.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { put(it) }
            }.toString()

        internal fun parseExactStringSet(array: JSONArray?): Set<String> {
            if (array == null) return emptySet()
            val out = LinkedHashSet<String>()
            for (i in 0 until array.length()) {
                val item = array.optString(i, "").trim()
                if (item.isNotEmpty()) out.add(item)
            }
            return out
        }

        internal fun parseExactStringSet(raw: String?): Set<String> {
            if (raw.isNullOrBlank()) return emptySet()
            return runCatching { parseExactStringSet(JSONArray(raw)) }.getOrDefault(emptySet())
        }

        internal fun parseStringSet(array: JSONArray?): Set<String> {
            if (array == null) return emptySet()
            val out = LinkedHashSet<String>()
            for (i in 0 until array.length()) {
                val item = array.optString(i, "")
                if (item.isNotBlank()) out.add(item)
            }
            return normalizeLocalMusicFolders(out)
        }

        internal fun parseStringSet(raw: String?): Set<String> {
            if (raw.isNullOrBlank()) return emptySet()
            return runCatching { parseStringSet(JSONArray(raw)) }.getOrDefault(emptySet())
        }

        internal fun normalizeUserDisplayName(raw: String?): String =
            raw?.trim()
                ?.filter { !it.isISOControl() }
                ?.take(MAX_USER_DISPLAY_NAME_LENGTH)
                .orEmpty()

        internal fun normalizeLyricFontId(raw: String?): String =
            raw?.trim()
                ?.filter { !it.isISOControl() }
                ?.take(MAX_LYRIC_FONT_ID_LENGTH)
                ?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_LYRIC_FONT_ID

        internal fun encodeBands(bands: List<Float>): String =
            JSONArray().apply { bands.forEach { put(it.toDouble()) } }.toString()

        internal fun parseBands(raw: String?, fallback: List<Float>): List<Float> {
            if (raw.isNullOrBlank()) return fallback
            return runCatching {
                val array = JSONArray(raw)
                val parsed = List(array.length()) { index ->
                    array.optDouble(index, 0.0).toFloat()
                }
                migrateOrSanitizeBands(parsed)
            }.getOrDefault(fallback)
        }

        fun sanitizeEqBands(bandsDb: List<Float>): List<Float> = migrateOrSanitizeBands(bandsDb)

        fun sanitizeCustomEqPresetName(name: String): String? {
            val trimmed = name.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_CUSTOM_EQ_PRESET_NAME_LENGTH) return null
            if (trimmed.any { it.isISOControl() }) return null
            if (RESERVED_EQ_PRESET_NAMES.any { it.equals(trimmed, ignoreCase = true) }) return null
            return trimmed
        }

        fun resolveBuiltinEqPresetBands(name: String): List<Float>? {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return null
            return BUILTIN_EQ_PRESET_CURVES.firstOrNull { (builtin, _) ->
                builtin.equals(trimmed, ignoreCase = true)
            }?.second?.toList()
        }

        fun canonicalEqPresetName(state: SonataSettingsState, presetName: String): String? {
            val trimmed = presetName.trim()
            if (trimmed.isEmpty()) return null
            BUILTIN_EQ_PRESET_CURVES.firstOrNull { (builtin, _) ->
                builtin.equals(trimmed, ignoreCase = true)
            }?.let { return it.first }
            return state.customEqPresets.firstOrNull {
                it.name.equals(trimmed, ignoreCase = true)
            }?.name
        }

        fun resolveEqPresetBands(state: SonataSettingsState, presetName: String): List<Float>? {
            resolveBuiltinEqPresetBands(presetName)?.let { return it }
            val trimmed = presetName.trim()
            if (trimmed.isEmpty()) return null
            return state.customEqPresets.firstOrNull {
                it.name.equals(trimmed, ignoreCase = true)
            }?.let { sanitizeEqBands(it.bandsDb) }
        }

        fun saveCustomEqPreset(
            state: SonataSettingsState,
            name: String,
            bandsDb: List<Float>,
        ): SonataSettingsState? {
            val cleanName = sanitizeCustomEqPresetName(name) ?: return null
            val cleanBands = sanitizeEqBands(bandsDb)
            val updatedPresets = state.customEqPresets.toMutableList()
            val existingIndex = updatedPresets.indexOfFirst { it.name.equals(cleanName, ignoreCase = true) }
            val entry = CustomEqPreset(name = cleanName, bandsDb = cleanBands)
            if (existingIndex >= 0) {
                updatedPresets[existingIndex] = entry
            } else {
                updatedPresets.add(entry)
            }
            val updatedProfiles = state.deviceEqProfiles.mapValues { (_, bound) ->
                if (bound.equals(cleanName, ignoreCase = true)) cleanName else bound
            }
            return sanitize(
                state.copy(
                    eqPreset = cleanName,
                    eqBandsDb = cleanBands,
                    customEqPresets = updatedPresets,
                    deviceEqProfiles = updatedProfiles,
                ),
            )
        }

        fun deleteCustomEqPreset(
            state: SonataSettingsState,
            name: String,
        ): SonataSettingsState {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return state
            val remaining = state.customEqPresets.filterNot { it.name.equals(trimmed, ignoreCase = true) }
            if (remaining.size == state.customEqPresets.size) return state
            val prunedProfiles = state.deviceEqProfiles.filterValues { bound ->
                !bound.equals(trimmed, ignoreCase = true)
            }
            val nextPreset = if (state.eqPreset.equals(trimmed, ignoreCase = true)) {
                "Custom"
            } else {
                state.eqPreset
            }
            return sanitize(
                state.copy(
                    eqPreset = nextPreset,
                    customEqPresets = remaining,
                    deviceEqProfiles = prunedProfiles,
                ),
            )
        }

        fun setDeviceEqProfile(
            state: SonataSettingsState,
            deviceId: String,
            presetName: String?,
        ): SonataSettingsState {
            val cleanDeviceId = deviceId.trim()
            if (cleanDeviceId.isEmpty()) return state
            val updatedProfiles = state.deviceEqProfiles.toMutableMap()
            if (presetName.isNullOrBlank()) {
                updatedProfiles.remove(cleanDeviceId)
            } else {
                val canonical = canonicalEqPresetName(state, presetName) ?: return state
                updatedProfiles[cleanDeviceId] = canonical
            }
            return sanitize(state.copy(deviceEqProfiles = updatedProfiles))
        }

        fun resolveAutoEqForDevice(
            state: SonataSettingsState,
            deviceId: String,
        ): AutoEqResolution? {
            if (!state.deviceAutoEqEnabled) return null
            val cleanDeviceId = deviceId.trim()
            if (cleanDeviceId.isEmpty()) return null
            val boundName = state.deviceEqProfiles[cleanDeviceId] ?: return null
            val canonical = canonicalEqPresetName(state, boundName) ?: return null
            if (canonical == "Flat") {
                return AutoEqResolution(
                    presetName = "Flat",
                    bandsDb = List(EqDefaults.BAND_COUNT) { 0f },
                    eqEnabled = false,
                )
            }
            val bands = resolveEqPresetBands(state, canonical) ?: return null
            return AutoEqResolution(
                presetName = canonical,
                bandsDb = bands,
                eqEnabled = true,
            )
        }

        internal fun sanitizeCustomEqPresets(presets: List<CustomEqPreset>): List<CustomEqPreset> {
            val deduped = LinkedHashMap<String, CustomEqPreset>()
            presets.forEach { preset ->
                val cleanName = sanitizeCustomEqPresetName(preset.name) ?: return@forEach
                val cleanBands = sanitizeEqBands(preset.bandsDb)
                val key = cleanName.lowercase(Locale.ROOT)
                deduped.remove(key)
                deduped[key] = CustomEqPreset(name = cleanName, bandsDb = cleanBands)
            }
            return deduped.values.toList()
        }

        internal fun encodeCustomEqPresetsJsonArray(presets: List<CustomEqPreset>): JSONArray =
            JSONArray().apply {
                sanitizeCustomEqPresets(presets).forEach { preset ->
                    put(
                        JSONObject().apply {
                            put("name", preset.name)
                            put("bands_db", JSONArray().apply { preset.bandsDb.forEach { put(it.toDouble()) } })
                        },
                    )
                }
            }

        internal fun encodeCustomMaterialPalettesJsonArray(palettes: List<CustomMaterialPalette>): JSONArray =
            JSONArray().apply {
                palettes.take(24).forEach { p ->
                    val cleanName = p.name.trim().take(40)
                    val cleanId = p.id.trim().take(64)
                    if (cleanId.isNotEmpty() && cleanName.isNotEmpty() && p.seedArgb != 0L) {
                        put(
                            JSONObject().apply {
                                put("id", cleanId)
                                put("name", cleanName)
                                put("seed_argb", p.seedArgb)
                                put("secondary_argb", p.secondaryArgb)
                                put("tertiary_argb", p.tertiaryArgb)
                                put("style", p.style.name)
                            },
                        )
                    }
                }
            }

        internal fun encodeCustomMaterialPalettes(palettes: List<CustomMaterialPalette>): String =
            encodeCustomMaterialPalettesJsonArray(palettes).toString()

        internal fun parseCustomMaterialPalettes(array: JSONArray?): List<CustomMaterialPalette> {
            if (array == null) return emptyList()
            val out = ArrayList<CustomMaterialPalette>(array.length())
            val seen = HashSet<String>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val name = obj.optString("name", "").trim()
                val seed = obj.optLong("seed_argb", 0L)
                if (id.isEmpty() || name.isEmpty() || seed == 0L || !seen.add(id)) continue
                val sec = obj.optLong("secondary_argb", 0L)
                val ter = obj.optLong("tertiary_argb", 0L)
                val style = runCatching {
                    MaterialPaletteStyle.valueOf(obj.optString("style", MaterialPaletteStyle.TONAL_SPOT.name))
                }.getOrDefault(MaterialPaletteStyle.TONAL_SPOT)
                out.add(
                    CustomMaterialPalette(
                        id = id,
                        name = name,
                        seedArgb = seed,
                        secondaryArgb = sec,
                        tertiaryArgb = ter,
                        style = style,
                    ),
                )
            }
            return out.take(24)
        }

        internal fun parseCustomMaterialPalettes(raw: String?): List<CustomMaterialPalette> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching { parseCustomMaterialPalettes(JSONArray(raw)) }.getOrDefault(emptyList())
        }

        internal fun encodeCustomEqPresets(presets: List<CustomEqPreset>): String =
            encodeCustomEqPresetsJsonArray(presets).toString()

        internal fun parseCustomEqPresets(array: JSONArray?): List<CustomEqPreset> {
            if (array == null) return emptyList()
            val out = mutableListOf<CustomEqPreset>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val name = obj.optString("name", "")
                val bandsArray = obj.optJSONArray("bands_db") ?: obj.optJSONArray("bandsDb")
                val bands = if (bandsArray != null) {
                    val rawList = List(bandsArray.length()) { idx ->
                        bandsArray.optDouble(idx, 0.0).toFloat()
                    }
                    migrateOrSanitizeBands(rawList)
                } else {
                    List(EQ_BAND_COUNT) { 0f }
                }
                out.add(CustomEqPreset(name = name, bandsDb = bands))
            }
            return sanitizeCustomEqPresets(out)
        }

        internal fun parseCustomEqPresets(raw: String?): List<CustomEqPreset> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching { parseCustomEqPresets(JSONArray(raw)) }.getOrDefault(emptyList())
        }

        internal fun encodeDeviceEqProfilesJsonObject(profiles: Map<String, String>): JSONObject =
            JSONObject().apply {
                profiles.forEach { (deviceId, presetName) ->
                    val cleanDevice = deviceId.trim()
                    val cleanPreset = presetName.trim()
                    if (cleanDevice.isNotEmpty() && cleanPreset.isNotEmpty()) {
                        put(cleanDevice, cleanPreset)
                    }
                }
            }

        internal fun encodeDeviceEqProfiles(profiles: Map<String, String>): String =
            encodeDeviceEqProfilesJsonObject(profiles).toString()

        internal fun parseDeviceEqProfiles(obj: JSONObject?): Map<String, String> {
            if (obj == null) return emptyMap()
            val out = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.optString(key, "")
                if (key.isNotBlank() && value.isNotBlank()) {
                    out[key.trim()] = value.trim()
                }
            }
            return out
        }

        internal fun parseDeviceEqProfiles(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            return runCatching { parseDeviceEqProfiles(JSONObject(raw)) }.getOrDefault(emptyMap())
        }

        internal fun parseThemeMode(raw: String?, fallback: ThemeMode): ThemeMode {
            val normalized = raw?.trim()?.uppercase() ?: return fallback
            return when (normalized) {
                "LIGHT", "BASIC_LIGHT", "VIOLET_LIGHT", "MOONFLOWER_LIGHT", "IMPERIAL_VIOLET" -> ThemeMode.LIGHT
                "DARK", "BASIC_DARK", "VIOLET_DARK", "MOONFLOWER_DARK", "ELECTRIC_LAVENDER", "AMOLED" -> ThemeMode.DARK
                "SYSTEM" -> ThemeMode.SYSTEM
                else -> runCatching { ThemeMode.valueOf(normalized) }.getOrDefault(fallback)
            }
        }

        internal fun sanitizeLyricsProviderOrder(order: List<String>?): List<String> {
            val out = LinkedHashSet<String>()
            order.orEmpty().forEach { raw ->
                val clean = raw.trim().lowercase(Locale.ROOT)
                if (clean.isNotEmpty() && clean.length <= 32) {
                    out.add(clean)
                }
            }
            DEFAULT_LYRICS_PROVIDER_ORDER.forEach { out.add(it) }
            return out.toList()
        }

        internal fun encodeLyricsProviderOrder(order: List<String>): String =
            JSONArray().apply { sanitizeLyricsProviderOrder(order).forEach { put(it) } }.toString()

        internal fun parseLyricsProviderOrder(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return DEFAULT_LYRICS_PROVIDER_ORDER
            val parsed = runCatching {
                val arr = JSONArray(raw)
                List(arr.length()) { idx -> arr.optString(idx, "") }
            }.getOrNull()
            return sanitizeLyricsProviderOrder(parsed)
        }

        internal fun parseLyricsProviderOrderJsonArray(arr: JSONArray?): List<String> {
            if (arr == null) return DEFAULT_LYRICS_PROVIDER_ORDER
            return sanitizeLyricsProviderOrder(List(arr.length()) { idx -> arr.optString(idx, "") })
        }
    }
}
