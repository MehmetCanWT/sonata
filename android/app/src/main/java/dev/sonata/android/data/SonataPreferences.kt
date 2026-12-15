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
    val downloadStorageLocation: DownloadStorageLocation = DownloadStorageLocation.INTERNAL,
    val wifiOnlyDownloads: Boolean = true,
    val exportDownloads: Boolean = false,
    val autoDownloadLiked: Boolean = false,
    val downloadVideosIfAvailable: Boolean = false,
    val videoDownloadQuality: VideoDownloadQuality = VideoDownloadQuality.P720,
    val smartOfflineSyncEnabled: Boolean = false,
    val smartSyncPinnedPlaylists: Boolean = true,
    val smartSyncLikedSongs: Boolean = true,
    val smartSyncWifiOnly: Boolean = true,
    val smartSyncStorageLimitGb: Int = DEFAULT_STORAGE_LIMIT_GB,
    val smartSyncIntervalHours: Int = DEFAULT_SMART_SYNC_INTERVAL_HOURS,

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

    // Sonata Connect & Scrobbling (non-secret flags & device label only; tokens/keys stay isolated)
    val connectEnabled: Boolean = false,
    val connectDeviceName: String = SonataPreferences.DEFAULT_CONNECT_DEVICE_NAME,
    val lastFmEnabled: Boolean = false,
    val listenBrainzEnabled: Boolean = false,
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
        downloadStorageLocation == DownloadStorageLocation.EXTERNAL || exportDownloads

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
 * Persistent preference store for Sonata Android backed by [SharedPreferences].
 *
 * Exposes a reactive [state] flow for Compose and playback services, atomic state
 * updates, per-track lyric timing offsets, and secret-free JSON backup/restore.
 */
class SonataPreferences(
    context: Context,
    private val secretCipher: SecretCipher = AndroidKeyStoreSecretCipher,
) {

    private val appContext = context.applicationContext ?: context
    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val discordAuthPrefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(DISCORD_AUTH_PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val lock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var stateLoaded = false
    private var trackOffsetsCache: MutableMap<String, Long>? = null

    private val _state = MutableStateFlow(SonataSettingsState())
    val state: StateFlow<SonataSettingsState> = _state.asStateFlow()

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

    private val _connectEnabled = MutableStateFlow(false)
    val connectEnabled: StateFlow<Boolean> = _connectEnabled.asStateFlow()

    private val _connectDeviceName = MutableStateFlow(DEFAULT_CONNECT_DEVICE_NAME)
    val connectDeviceName: StateFlow<String> = _connectDeviceName.asStateFlow()

    private val _lastFmEnabled = MutableStateFlow(false)
    val lastFmEnabled: StateFlow<Boolean> = _lastFmEnabled.asStateFlow()

    private val _listenBrainzEnabled = MutableStateFlow(false)
    val listenBrainzEnabled: StateFlow<Boolean> = _listenBrainzEnabled.asStateFlow()

    private val _discordToken = MutableStateFlow<String?>(null)
    val discordToken: StateFlow<String?> = _discordToken.asStateFlow()

    init {
        ioScope.launch {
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
     * Ensures persisted preferences have been loaded from [SharedPreferences] and returns the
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
        stateLoaded = true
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
        _connectEnabled.value = next.connectEnabled
        _connectDeviceName.value = next.connectDeviceName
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
     * Persists or clears the Discord user token in dedicated private [SharedPreferences].
     */
    fun setDiscordToken(token: String?) {
        val cleaned = DiscordApplication.sanitizeToken(token)
        synchronized(lock) {
            ensureStateLoadedLocked()
            val editor = discordAuthPrefs.edit()
            if (cleaned == null) {
                editor.remove(KEY_DISCORD_AUTH_SECRET)
            } else {
                editor.putString(KEY_DISCORD_AUTH_SECRET, secretCipher.encrypt(cleaned))
            }
            editor.apply()
            _discordToken.value = cleaned
        }
    }

    fun clearDiscordToken() {
        setDiscordToken(null)
    }

    fun hasDiscordToken(): Boolean = !getDiscordToken().isNullOrBlank()

    private fun readDiscordToken(): String? {
        val stored = discordAuthPrefs.getString(KEY_DISCORD_AUTH_SECRET, null) ?: return null
        val decrypted = secretCipher.decrypt(stored) ?: return null
        val cleaned = DiscordApplication.sanitizeToken(decrypted) ?: return null
        if (!secretCipher.isEncrypted(stored)) {
            discordAuthPrefs.edit()
                .putString(KEY_DISCORD_AUTH_SECRET, secretCipher.encrypt(cleaned))
                .apply()
        }
        return cleaned
    }

    /**
     * Applies [transform] to the current [SonataSettingsState], normalizes bounded values,
     * persists all fields atomically to [SharedPreferences], and publishes the updated state.
     */
    fun update(transform: (SonataSettingsState) -> SonataSettingsState) {
        synchronized(lock) {
            ensureStateLoadedLocked()
            val next = sanitize(transform(_state.value))
            if (next == _state.value) return
            writeState(next)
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
     * Enables or disables the Sonata Connect LAN client.
     */
    fun setConnectEnabled(enabled: Boolean) {
        update { it.copy(connectEnabled = enabled) }
    }

    /**
     * Updates the user-visible device name advertised to Sonata Connect peers.
     */
    fun setConnectDeviceName(name: String) {
        val normalized = normalizeConnectDeviceName(name)
        update { it.copy(connectDeviceName = normalized) }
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
            writeState(restored, restoredOffsets)
            publishStateFlowsLocked(restored)
            stateLoaded = true
        }
        return true
    }

    private fun readState(): SonataSettingsState {
        val defaults = SonataSettingsState()
        val rawBands = prefs.getString(KEY_EQ_BANDS_DB, null)
        val parsedBands = parseBands(rawBands, defaults.eqBandsDb)
        val parsedCustomPresets = parseCustomEqPresets(prefs.getString(KEY_CUSTOM_EQ_PRESETS, null))
        val parsedDeviceProfiles = parseDeviceEqProfiles(prefs.getString(KEY_DEVICE_EQ_PROFILES, null))

        return sanitize(
            SonataSettingsState(
                onboardingCompleted = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, defaults.onboardingCompleted),
                userDisplayName = prefs.getString(KEY_USER_DISPLAY_NAME, null) ?: defaults.userDisplayName,
                appLanguage = parseEnum(prefs.getString(KEY_APP_LANGUAGE, null), defaults.appLanguage),
                designTheme = parseEnum(prefs.getString(KEY_DESIGN_THEME, null), defaults.designTheme),
                themeMode = parseThemeMode(prefs.getString(KEY_THEME_MODE, null), defaults.themeMode),
                widgetTheme = parseEnum(prefs.getString(KEY_WIDGET_THEME, null), defaults.widgetTheme),
                materialDynamicColor = prefs.getBoolean(
                    KEY_MATERIAL_DYNAMIC_COLOR,
                    defaults.materialDynamicColor,
                ),
                liquidGlassEnabled = prefs.getBoolean(KEY_LIQUID_GLASS_ENABLED, defaults.liquidGlassEnabled),
                glassPerformance = prefs.getBoolean(KEY_GLASS_PERFORMANCE, defaults.glassPerformance),
                reduceDynamicBlur = prefs.getBoolean(KEY_REDUCE_DYNAMIC_BLUR, defaults.reduceDynamicBlur),
                reduceAnimation = prefs.getBoolean(KEY_REDUCE_ANIMATION, defaults.reduceAnimation),
                animatedArtwork = prefs.getBoolean(KEY_ANIMATED_ARTWORK, defaults.animatedArtwork),
                animatedArtworkCellular = prefs.getBoolean(
                    KEY_ANIMATED_ARTWORK_CELLULAR,
                    defaults.animatedArtworkCellular,
                ),
                artworkTintedPages = prefs.getBoolean(KEY_ARTWORK_TINTED_PAGES, defaults.artworkTintedPages),
                fullScreenCoverArt = prefs.getBoolean(KEY_FULL_SCREEN_COVER_ART, defaults.fullScreenCoverArt),
                fullScreenDetailCover = prefs.getBoolean(
                    KEY_FULL_SCREEN_DETAIL_COVER,
                    defaults.fullScreenDetailCover,
                ),
                showTotalDuration = prefs.getBoolean(KEY_SHOW_TOTAL_DURATION, defaults.showTotalDuration),
                hideLyricsPreview = prefs.getBoolean(KEY_HIDE_LYRICS_PREVIEW, defaults.hideLyricsPreview),
                playerBackdropMode = parseEnum(
                    prefs.getString(KEY_PLAYER_BACKDROP_MODE, null),
                    defaults.playerBackdropMode,
                ),
                fpsLimit = prefs.getInt(KEY_FPS_LIMIT, defaults.fpsLimit),

                hideRecents = prefs.getBoolean(KEY_HIDE_RECENTS, defaults.hideRecents),
                hideTopPicks = prefs.getBoolean(KEY_HIDE_TOP_PICKS, defaults.hideTopPicks),
                hideHomeMoods = prefs.getBoolean(KEY_HIDE_HOME_MOODS, defaults.hideHomeMoods),
                hideHomeVideos = prefs.getBoolean(KEY_HIDE_HOME_VIDEOS, defaults.hideHomeVideos),
                squareVideoThumbnails = prefs.getBoolean(
                    KEY_SQUARE_VIDEO_THUMBNAILS,
                    defaults.squareVideoThumbnails,
                ),

                audioQuality = parseEnum(prefs.getString(KEY_AUDIO_QUALITY, null), defaults.audioQuality),
                preferHighQuality = prefs.getBoolean(KEY_PREFER_HIGH_QUALITY, defaults.preferHighQuality),
                gaplessEnabled = prefs.getBoolean(KEY_GAPLESS_ENABLED, defaults.gaplessEnabled),
                crossfadeEnabled = prefs.getBoolean(KEY_CROSSFADE_ENABLED, defaults.crossfadeEnabled),
                crossfadeSeconds = prefs.getInt(KEY_CROSSFADE_SECONDS, defaults.crossfadeSeconds),
                automixEnabled = prefs.getBoolean(KEY_AUTOMIX_ENABLED, defaults.automixEnabled),
                normalizationMode = NormalizationMode.fromId(
                    raw = prefs.getString(KEY_NORMALIZATION_MODE, null),
                    legacyEnabled = prefs.getBoolean(KEY_LOUDNESS_NORM_ENABLED, false),
                ),
                skipSilenceEnabled = prefs.getBoolean(KEY_SKIP_SILENCE_ENABLED, defaults.skipSilenceEnabled),
                usbBitPerfectEnabled = prefs.getBoolean(KEY_USB_BIT_PERFECT_ENABLED, defaults.usbBitPerfectEnabled),
                sleepTimerFadeOut = prefs.getBoolean(KEY_SLEEP_TIMER_FADE_OUT, defaults.sleepTimerFadeOut),
                playbackSpeed = prefs.getFloat(KEY_PLAYBACK_SPEED, defaults.playbackSpeed),
                eqEnabled = prefs.getBoolean(KEY_EQ_ENABLED, defaults.eqEnabled),
                eqPreset = prefs.getString(KEY_EQ_PRESET, defaults.eqPreset)
                    ?.takeIf { it.isNotBlank() }
                    ?: defaults.eqPreset,
                eqBandsDb = parsedBands,
                eqStateJson = prefs.getString(KEY_EQ_STATE_JSON, "") ?: "",
                customEqPresets = parsedCustomPresets,
                deviceAutoEqEnabled = prefs.getBoolean(KEY_DEVICE_AUTO_EQ_ENABLED, defaults.deviceAutoEqEnabled),
                deviceEqProfiles = parsedDeviceProfiles,
                autoplayEnabled = prefs.getBoolean(KEY_AUTOPLAY_ENABLED, defaults.autoplayEnabled),
                shuffleEnabled = prefs.getBoolean(KEY_SHUFFLE_ENABLED, defaults.shuffleEnabled),
                shuffledPlaylistIds = parseExactStringSet(prefs.getString(KEY_SHUFFLED_PLAYLIST_IDS, null)),
                repeatMode = prefs.getInt(KEY_REPEAT_MODE, defaults.repeatMode),

                lyricsBlurEnabled = prefs.getBoolean(KEY_LYRICS_BLUR_ENABLED, defaults.lyricsBlurEnabled),
                lyricsTranslationEnabled = prefs.getBoolean(
                    KEY_LYRICS_TRANSLATION_ENABLED,
                    defaults.lyricsTranslationEnabled,
                ),
                lyricsTranslationLang = run {
                    val hasCustomLang = prefs.getBoolean(KEY_LYRICS_TRANSLATION_LANG_CUSTOM, false)
                    val stored = prefs.getString(KEY_LYRICS_TRANSLATION_LANG, null)
                        ?.trim()
                        ?.lowercase(Locale.ROOT)
                    when {
                        stored.isNullOrEmpty() -> SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO
                        !hasCustomLang && stored == "en" -> SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO
                        else -> stored
                    }
                },
                lyricsRomanizationEnabled = prefs.getBoolean(
                    KEY_LYRICS_ROMANIZATION_ENABLED,
                    defaults.lyricsRomanizationEnabled,
                ),
                lyricsOffsetMs = prefs.getLong(KEY_LYRICS_OFFSET_MS, defaults.lyricsOffsetMs),
                prioritizeWordSync = prefs.getBoolean(KEY_PRIORITIZE_WORD_SYNC, defaults.prioritizeWordSync),
                lyricFontId = prefs.getString(KEY_LYRIC_FONT_ID, null) ?: defaults.lyricFontId,
                lyricsProviderOrder = parseLyricsProviderOrder(
                    prefs.getString(KEY_LYRICS_PROVIDER_ORDER, null),
                ),

                downloadQuality = parseEnum(prefs.getString(KEY_DOWNLOAD_QUALITY, null), defaults.downloadQuality),
                downloadIncludeJioSaavn = prefs.getBoolean(
                    KEY_DOWNLOAD_INCLUDE_JIOSAAVN,
                    defaults.downloadIncludeJioSaavn,
                ),
                downloadIncludeExtensions = prefs.getBoolean(
                    KEY_DOWNLOAD_INCLUDE_EXTENSIONS,
                    defaults.downloadIncludeExtensions,
                ),
                autoDownloadPlayedFlac = prefs.getBoolean(
                    KEY_AUTO_DOWNLOAD_PLAYED_FLAC,
                    defaults.autoDownloadPlayedFlac,
                ),
                autoUpgradeDownloadsToFlac = prefs.getBoolean(
                    KEY_AUTO_UPGRADE_DOWNLOADS_TO_FLAC,
                    defaults.autoUpgradeDownloadsToFlac,
                ),
                downloadStorageLocation = parseEnum(
                    prefs.getString(KEY_DOWNLOAD_STORAGE_LOCATION, null),
                    if (prefs.getBoolean(KEY_EXPORT_DOWNLOADS, defaults.exportDownloads)) {
                        DownloadStorageLocation.EXTERNAL
                    } else {
                        defaults.downloadStorageLocation
                    },
                ),
                wifiOnlyDownloads = prefs.getBoolean(KEY_WIFI_ONLY_DOWNLOADS, defaults.wifiOnlyDownloads),
                exportDownloads = prefs.getBoolean(KEY_EXPORT_DOWNLOADS, defaults.exportDownloads),
                autoDownloadLiked = prefs.getBoolean(KEY_AUTO_DOWNLOAD_LIKED, defaults.autoDownloadLiked),
                downloadVideosIfAvailable = prefs.getBoolean(
                    KEY_DOWNLOAD_VIDEOS_IF_AVAILABLE,
                    defaults.downloadVideosIfAvailable,
                ),
                videoDownloadQuality = parseEnum(
                    prefs.getString(KEY_VIDEO_DOWNLOAD_QUALITY, null),
                    defaults.videoDownloadQuality,
                ),
                smartOfflineSyncEnabled = prefs.getBoolean(
                    KEY_SMART_OFFLINE_SYNC_ENABLED,
                    defaults.smartOfflineSyncEnabled,
                ),
                smartSyncPinnedPlaylists = prefs.getBoolean(
                    KEY_SMART_SYNC_PINNED_PLAYLISTS,
                    defaults.smartSyncPinnedPlaylists,
                ),
                smartSyncLikedSongs = prefs.getBoolean(
                    KEY_SMART_SYNC_LIKED_SONGS,
                    defaults.smartSyncLikedSongs,
                ),
                smartSyncWifiOnly = prefs.getBoolean(
                    KEY_SMART_SYNC_WIFI_ONLY,
                    defaults.smartSyncWifiOnly,
                ),
                smartSyncStorageLimitGb = prefs.getInt(
                    KEY_SMART_SYNC_STORAGE_LIMIT_GB,
                    defaults.smartSyncStorageLimitGb,
                ).coerceIn(MIN_STORAGE_LIMIT_GB, MAX_STORAGE_LIMIT_GB),
                smartSyncIntervalHours = sanitizeSmartSyncIntervalHours(
                    prefs.getInt(KEY_SMART_SYNC_INTERVAL_HOURS, defaults.smartSyncIntervalHours),
                ),
                anonymousUsageStatsEnabled = prefs.getBoolean(
                    KEY_ANONYMOUS_USAGE_STATS_ENABLED,
                    defaults.anonymousUsageStatsEnabled,
                ),

                hideStatusBarInPlayer = prefs.getBoolean(
                    KEY_HIDE_STATUS_BAR_IN_PLAYER,
                    defaults.hideStatusBarInPlayer,
                ),
                hideSongStatus = prefs.getBoolean(KEY_HIDE_SONG_STATUS, defaults.hideSongStatus),
                stopMusicOnClose = prefs.getBoolean(KEY_STOP_MUSIC_ON_CLOSE, defaults.stopMusicOnClose),
                showNerdStats = prefs.getBoolean(KEY_SHOW_NERD_STATS, defaults.showNerdStats),
                jioSaavnEnabled = prefs.getBoolean(KEY_JIOSAAVN_ENABLED, defaults.jioSaavnEnabled),
                personalOnlyMode = prefs.getBoolean(KEY_PERSONAL_ONLY_MODE, defaults.personalOnlyMode),
                localMusicEnabled = prefs.getBoolean(KEY_LOCAL_MUSIC_ENABLED, defaults.localMusicEnabled),
                excludeNonMusicAudio = prefs.getBoolean(
                    KEY_EXCLUDE_NON_MUSIC_AUDIO,
                    defaults.excludeNonMusicAudio,
                ),
                localMusicMinDurationSecs = prefs.getInt(
                    KEY_LOCAL_MUSIC_MIN_DURATION_SECS,
                    defaults.localMusicMinDurationSecs,
                ),
                localMusicFolders = parseStringSet(prefs.getString(KEY_LOCAL_MUSIC_FOLDERS, null)),
                attributePersonalToYtm = prefs.getBoolean(
                    KEY_ATTRIBUTE_PERSONAL_TO_YTM,
                    defaults.attributePersonalToYtm,
                ),
                suppressVideoAudioQualityWarning = prefs.getBoolean(
                    KEY_SUPPRESS_VIDEO_AUDIO_WARNING,
                    defaults.suppressVideoAudioQualityWarning,
                ),
                videoQuality = parseEnum(prefs.getString(KEY_VIDEO_QUALITY, null), defaults.videoQuality),
                discordRpcEnabled = prefs.getBoolean(KEY_DISCORD_RPC_ENABLED, defaults.discordRpcEnabled),
                discordAppId = DiscordApplication.DEFAULT_APP_ID,
                discordActivityType = parseEnum(
                    prefs.getString(KEY_DISCORD_ACTIVITY_TYPE, null),
                    defaults.discordActivityType,
                ),
                discordShowTimestamps = prefs.getBoolean(
                    KEY_DISCORD_SHOW_TIMESTAMPS,
                    defaults.discordShowTimestamps,
                ),
                discordShowArtwork = prefs.getBoolean(KEY_DISCORD_SHOW_ARTWORK, defaults.discordShowArtwork),
                discordShowButtons = prefs.getBoolean(KEY_DISCORD_SHOW_BUTTONS, defaults.discordShowButtons),
                connectEnabled = prefs.getBoolean(KEY_CONNECT_ENABLED, defaults.connectEnabled),
                connectDeviceName = prefs.getString(KEY_CONNECT_DEVICE_NAME, null)
                    ?: defaults.connectDeviceName,
                lastFmEnabled = prefs.getBoolean(KEY_LASTFM_ENABLED, defaults.lastFmEnabled),
                listenBrainzEnabled = prefs.getBoolean(KEY_LISTENBRAINZ_ENABLED, defaults.listenBrainzEnabled),
            ),
        )
    }

    private fun writeState(
        state: SonataSettingsState,
        trackOffsetsOverride: Map<String, Long>? = null,
    ) {
        val editor = prefs.edit()
            .putBoolean(KEY_ONBOARDING_COMPLETED, state.onboardingCompleted)
            .putString(KEY_USER_DISPLAY_NAME, state.userDisplayName)
            .putString(KEY_APP_LANGUAGE, state.appLanguage.name)
            .putString(KEY_DESIGN_THEME, state.designTheme.name)
            .putString(KEY_THEME_MODE, state.themeMode.name)
            .putString(KEY_WIDGET_THEME, state.widgetTheme.name)
            .putBoolean(KEY_MATERIAL_DYNAMIC_COLOR, state.materialDynamicColor)
            .putBoolean(KEY_LIQUID_GLASS_ENABLED, state.liquidGlassEnabled)
            .putBoolean(KEY_GLASS_PERFORMANCE, state.glassPerformance)
            .putBoolean(KEY_REDUCE_DYNAMIC_BLUR, state.reduceDynamicBlur)
            .putBoolean(KEY_REDUCE_ANIMATION, state.reduceAnimation)
            .putBoolean(KEY_ANIMATED_ARTWORK, state.animatedArtwork)
            .putBoolean(KEY_ANIMATED_ARTWORK_CELLULAR, state.animatedArtworkCellular)
            .putBoolean(KEY_ARTWORK_TINTED_PAGES, state.artworkTintedPages)
            .putBoolean(KEY_FULL_SCREEN_COVER_ART, state.fullScreenCoverArt)
            .putBoolean(KEY_FULL_SCREEN_DETAIL_COVER, state.fullScreenDetailCover)
            .putBoolean(KEY_SHOW_TOTAL_DURATION, state.showTotalDuration)
            .putBoolean(KEY_HIDE_LYRICS_PREVIEW, state.hideLyricsPreview)
            .putString(KEY_PLAYER_BACKDROP_MODE, state.playerBackdropMode.name)
            .putInt(KEY_FPS_LIMIT, state.fpsLimit)
            .putBoolean(KEY_HIDE_RECENTS, state.hideRecents)
            .putBoolean(KEY_HIDE_TOP_PICKS, state.hideTopPicks)
            .putBoolean(KEY_HIDE_HOME_MOODS, state.hideHomeMoods)
            .putBoolean(KEY_HIDE_HOME_VIDEOS, state.hideHomeVideos)
            .putBoolean(KEY_SQUARE_VIDEO_THUMBNAILS, state.squareVideoThumbnails)
            .putString(KEY_AUDIO_QUALITY, state.audioQuality.name)
            .putBoolean(KEY_PREFER_HIGH_QUALITY, state.preferHighQuality)
            .putBoolean(KEY_GAPLESS_ENABLED, state.gaplessEnabled)
            .putBoolean(KEY_CROSSFADE_ENABLED, state.crossfadeEnabled)
            .putInt(KEY_CROSSFADE_SECONDS, state.crossfadeSeconds)
            .putBoolean(KEY_AUTOMIX_ENABLED, state.automixEnabled)
            .putString(KEY_NORMALIZATION_MODE, state.normalizationMode.id)
            .putBoolean(KEY_LOUDNESS_NORM_ENABLED, state.loudnessNormEnabled)
            .putBoolean(KEY_SKIP_SILENCE_ENABLED, state.skipSilenceEnabled)
            .putBoolean(KEY_USB_BIT_PERFECT_ENABLED, state.usbBitPerfectEnabled)
            .putBoolean(KEY_SLEEP_TIMER_FADE_OUT, state.sleepTimerFadeOut)
            .putFloat(KEY_PLAYBACK_SPEED, state.playbackSpeed)
            .putBoolean(KEY_EQ_ENABLED, state.eqEnabled)
            .putString(KEY_EQ_PRESET, state.eqPreset)
            .putString(KEY_EQ_BANDS_DB, encodeBands(state.eqBandsDb))
            .putString(KEY_EQ_STATE_JSON, state.eqStateJson)
            .putString(KEY_CUSTOM_EQ_PRESETS, encodeCustomEqPresets(state.customEqPresets))
            .putBoolean(KEY_DEVICE_AUTO_EQ_ENABLED, state.deviceAutoEqEnabled)
            .putString(KEY_DEVICE_EQ_PROFILES, encodeDeviceEqProfiles(state.deviceEqProfiles))
            .putBoolean(KEY_AUTOPLAY_ENABLED, state.autoplayEnabled)
            .putBoolean(KEY_SHUFFLE_ENABLED, state.shuffleEnabled)
            .putString(KEY_SHUFFLED_PLAYLIST_IDS, encodeExactStringSet(state.shuffledPlaylistIds))
            .putInt(KEY_REPEAT_MODE, state.repeatMode)
            .putBoolean(KEY_LYRICS_BLUR_ENABLED, state.lyricsBlurEnabled)
            .putBoolean(KEY_LYRICS_TRANSLATION_ENABLED, state.lyricsTranslationEnabled)
            .putString(KEY_LYRICS_TRANSLATION_LANG, state.lyricsTranslationLang)
            .putBoolean(
                KEY_LYRICS_TRANSLATION_LANG_CUSTOM,
                state.lyricsTranslationLang != LYRICS_TRANSLATION_LANG_AUTO,
            )
            .putBoolean(KEY_LYRICS_ROMANIZATION_ENABLED, state.lyricsRomanizationEnabled)
            .putLong(KEY_LYRICS_OFFSET_MS, state.lyricsOffsetMs)
            .putBoolean(KEY_PRIORITIZE_WORD_SYNC, state.prioritizeWordSync)
            .putString(KEY_LYRIC_FONT_ID, state.lyricFontId)
            .putString(
                KEY_LYRICS_PROVIDER_ORDER,
                encodeLyricsProviderOrder(state.lyricsProviderOrder),
            )
            .putString(KEY_DOWNLOAD_QUALITY, state.downloadQuality.name)
            .putBoolean(KEY_DOWNLOAD_INCLUDE_JIOSAAVN, state.downloadIncludeJioSaavn)
            .putBoolean(KEY_DOWNLOAD_INCLUDE_EXTENSIONS, state.downloadIncludeExtensions)
            .putBoolean(KEY_AUTO_DOWNLOAD_PLAYED_FLAC, state.autoDownloadPlayedFlac)
            .putBoolean(KEY_AUTO_UPGRADE_DOWNLOADS_TO_FLAC, state.autoUpgradeDownloadsToFlac)
            .putString(KEY_DOWNLOAD_STORAGE_LOCATION, state.downloadStorageLocation.name)
            .putBoolean(KEY_WIFI_ONLY_DOWNLOADS, state.wifiOnlyDownloads)
            .putBoolean(KEY_EXPORT_DOWNLOADS, state.exportDownloads)
            .putBoolean(KEY_AUTO_DOWNLOAD_LIKED, state.autoDownloadLiked)
            .putBoolean(KEY_DOWNLOAD_VIDEOS_IF_AVAILABLE, state.downloadVideosIfAvailable)
            .putString(KEY_VIDEO_DOWNLOAD_QUALITY, state.videoDownloadQuality.name)
            .putBoolean(KEY_SMART_OFFLINE_SYNC_ENABLED, state.smartOfflineSyncEnabled)
            .putBoolean(KEY_SMART_SYNC_PINNED_PLAYLISTS, state.smartSyncPinnedPlaylists)
            .putBoolean(KEY_SMART_SYNC_LIKED_SONGS, state.smartSyncLikedSongs)
            .putBoolean(KEY_SMART_SYNC_WIFI_ONLY, state.smartSyncWifiOnly)
            .putInt(
                KEY_SMART_SYNC_STORAGE_LIMIT_GB,
                state.smartSyncStorageLimitGb.coerceIn(MIN_STORAGE_LIMIT_GB, MAX_STORAGE_LIMIT_GB),
            )
            .putInt(
                KEY_SMART_SYNC_INTERVAL_HOURS,
                sanitizeSmartSyncIntervalHours(state.smartSyncIntervalHours),
            )
            .putBoolean(KEY_ANONYMOUS_USAGE_STATS_ENABLED, state.anonymousUsageStatsEnabled)
            .putBoolean(KEY_HIDE_STATUS_BAR_IN_PLAYER, state.hideStatusBarInPlayer)
            .putBoolean(KEY_HIDE_SONG_STATUS, state.hideSongStatus)
            .putBoolean(KEY_STOP_MUSIC_ON_CLOSE, state.stopMusicOnClose)
            .putBoolean(KEY_SHOW_NERD_STATS, state.showNerdStats)
            .putBoolean(KEY_JIOSAAVN_ENABLED, state.jioSaavnEnabled)
            .putBoolean(KEY_PERSONAL_ONLY_MODE, state.personalOnlyMode)
            .putBoolean(KEY_LOCAL_MUSIC_ENABLED, state.localMusicEnabled)
            .putBoolean(KEY_EXCLUDE_NON_MUSIC_AUDIO, state.excludeNonMusicAudio)
            .putInt(KEY_LOCAL_MUSIC_MIN_DURATION_SECS, state.localMusicMinDurationSecs)
            .putString(KEY_LOCAL_MUSIC_FOLDERS, encodeStringSet(state.localMusicFolders))
            .putBoolean(KEY_ATTRIBUTE_PERSONAL_TO_YTM, state.attributePersonalToYtm)
            .putBoolean(KEY_SUPPRESS_VIDEO_AUDIO_WARNING, state.suppressVideoAudioQualityWarning)
            .putString(KEY_VIDEO_QUALITY, state.videoQuality.name)
            .putBoolean(KEY_DISCORD_RPC_ENABLED, state.discordRpcEnabled)
            .putString(KEY_DISCORD_APP_ID, DiscordApplication.DEFAULT_APP_ID)
            .putString(KEY_DISCORD_ACTIVITY_TYPE, state.discordActivityType.name)
            .putBoolean(KEY_DISCORD_SHOW_TIMESTAMPS, state.discordShowTimestamps)
            .putBoolean(KEY_DISCORD_SHOW_ARTWORK, state.discordShowArtwork)
            .putBoolean(KEY_DISCORD_SHOW_BUTTONS, state.discordShowButtons)
            .putBoolean(KEY_CONNECT_ENABLED, state.connectEnabled)
            .putString(KEY_CONNECT_DEVICE_NAME, state.connectDeviceName)
            .putBoolean(KEY_LASTFM_ENABLED, state.lastFmEnabled)
            .putBoolean(KEY_LISTENBRAINZ_ENABLED, state.listenBrainzEnabled)

        if (trackOffsetsOverride != null) {
            editor.putString(KEY_TRACK_LYRIC_OFFSETS, encodeTrackOffsets(trackOffsetsOverride))
        }

        editor.apply()
    }

    private fun getOrLoadTrackOffsetsLocked(): MutableMap<String, Long> {
        trackOffsetsCache?.let { return it }
        return LinkedHashMap(readTrackOffsets()).also { trackOffsetsCache = it }
    }

    private fun readTrackOffsets(): Map<String, Long> {
        val raw = prefs.getString(KEY_TRACK_LYRIC_OFFSETS, null) ?: return emptyMap()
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
        prefs.edit()
            .putString(KEY_TRACK_LYRIC_OFFSETS, encodeTrackOffsets(offsets))
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "sonata_preferences"
        private const val DISCORD_AUTH_PREFS_NAME = "sonata_discord_auth"
        private const val KEY_DISCORD_AUTH_SECRET = "discord_session_credential"

        private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T {
            if (raw.isNullOrBlank()) return fallback
            return runCatching { enumValueOf<T>(raw.trim().uppercase()) }.getOrDefault(fallback)
        }

        internal fun parseBackupJson(json: String): Pair<SonataSettingsState, Map<String, Long>>? {
            return runCatching {
                val root = JSONObject(json)
                if (root.optString(BACKUP_KEY_APP) != BACKUP_APP_ID) return null
                val schema = root.optInt(BACKUP_KEY_SCHEMA, -1)
                if (schema !in 1..BACKUP_SCHEMA_VERSION) return null

                val settingsObj = root.optJSONObject(BACKUP_KEY_SETTINGS) ?: return null
                val defaults = SonataSettingsState()

                val parsedBands = settingsObj.optJSONArray(KEY_EQ_BANDS_DB)?.let { array ->
                    List(array.length()) { index -> array.optDouble(index, 0.0).toFloat() }
                } ?: defaults.eqBandsDb
                val parsedCustomPresets = parseCustomEqPresets(settingsObj.optJSONArray(KEY_CUSTOM_EQ_PRESETS))
                val parsedDeviceProfiles = parseDeviceEqProfiles(settingsObj.optJSONObject(KEY_DEVICE_EQ_PROFILES))

                val restored = sanitize(
                    SonataSettingsState(
                        onboardingCompleted = settingsObj.optBoolean(
                            KEY_ONBOARDING_COMPLETED,
                            defaults.onboardingCompleted,
                        ),
                        userDisplayName = settingsObj.optString(
                            KEY_USER_DISPLAY_NAME,
                            defaults.userDisplayName,
                        ),
                        appLanguage = parseEnum(settingsObj.optString(KEY_APP_LANGUAGE), defaults.appLanguage),
                        designTheme = parseEnum(settingsObj.optString(KEY_DESIGN_THEME), defaults.designTheme),
                        themeMode = parseThemeMode(settingsObj.optString(KEY_THEME_MODE), defaults.themeMode),
                        widgetTheme = parseEnum(settingsObj.optString(KEY_WIDGET_THEME), defaults.widgetTheme),
                        materialDynamicColor = settingsObj.optBoolean(
                            KEY_MATERIAL_DYNAMIC_COLOR,
                            defaults.materialDynamicColor,
                        ),
                        liquidGlassEnabled = settingsObj.optBoolean(
                            KEY_LIQUID_GLASS_ENABLED,
                            defaults.liquidGlassEnabled,
                        ),
                        glassPerformance = settingsObj.optBoolean(KEY_GLASS_PERFORMANCE, defaults.glassPerformance),
                        reduceDynamicBlur = settingsObj.optBoolean(
                            KEY_REDUCE_DYNAMIC_BLUR,
                            defaults.reduceDynamicBlur,
                        ),
                        reduceAnimation = settingsObj.optBoolean(KEY_REDUCE_ANIMATION, defaults.reduceAnimation),
                        animatedArtwork = settingsObj.optBoolean(KEY_ANIMATED_ARTWORK, defaults.animatedArtwork),
                        animatedArtworkCellular = settingsObj.optBoolean(
                            KEY_ANIMATED_ARTWORK_CELLULAR,
                            defaults.animatedArtworkCellular,
                        ),
                        artworkTintedPages = settingsObj.optBoolean(
                            KEY_ARTWORK_TINTED_PAGES,
                            defaults.artworkTintedPages,
                        ),
                        fullScreenCoverArt = settingsObj.optBoolean(
                            KEY_FULL_SCREEN_COVER_ART,
                            defaults.fullScreenCoverArt,
                        ),
                        fullScreenDetailCover = settingsObj.optBoolean(
                            KEY_FULL_SCREEN_DETAIL_COVER,
                            defaults.fullScreenDetailCover,
                        ),
                        showTotalDuration = settingsObj.optBoolean(
                            KEY_SHOW_TOTAL_DURATION,
                            defaults.showTotalDuration,
                        ),
                        hideLyricsPreview = settingsObj.optBoolean(
                            KEY_HIDE_LYRICS_PREVIEW,
                            defaults.hideLyricsPreview,
                        ),
                        playerBackdropMode = parseEnum(
                            settingsObj.optString(KEY_PLAYER_BACKDROP_MODE),
                            defaults.playerBackdropMode,
                        ),
                        fpsLimit = settingsObj.optInt(KEY_FPS_LIMIT, defaults.fpsLimit),

                        hideRecents = settingsObj.optBoolean(KEY_HIDE_RECENTS, defaults.hideRecents),
                        hideTopPicks = settingsObj.optBoolean(KEY_HIDE_TOP_PICKS, defaults.hideTopPicks),
                        hideHomeMoods = settingsObj.optBoolean(KEY_HIDE_HOME_MOODS, defaults.hideHomeMoods),
                        hideHomeVideos = settingsObj.optBoolean(KEY_HIDE_HOME_VIDEOS, defaults.hideHomeVideos),
                        squareVideoThumbnails = settingsObj.optBoolean(
                            KEY_SQUARE_VIDEO_THUMBNAILS,
                            defaults.squareVideoThumbnails,
                        ),

                        audioQuality = parseEnum(settingsObj.optString(KEY_AUDIO_QUALITY), defaults.audioQuality),
                        preferHighQuality = settingsObj.optBoolean(
                            KEY_PREFER_HIGH_QUALITY,
                            defaults.preferHighQuality,
                        ),
                        gaplessEnabled = settingsObj.optBoolean(KEY_GAPLESS_ENABLED, defaults.gaplessEnabled),
                        crossfadeEnabled = settingsObj.optBoolean(KEY_CROSSFADE_ENABLED, defaults.crossfadeEnabled),
                        crossfadeSeconds = settingsObj.optInt(KEY_CROSSFADE_SECONDS, defaults.crossfadeSeconds),
                        automixEnabled = settingsObj.optBoolean(KEY_AUTOMIX_ENABLED, defaults.automixEnabled),
                        normalizationMode = NormalizationMode.fromId(
                            raw = settingsObj.optString(KEY_NORMALIZATION_MODE, "").takeIf { it.isNotBlank() },
                            legacyEnabled = settingsObj.optBoolean(KEY_LOUDNESS_NORM_ENABLED, false),
                        ),
                        skipSilenceEnabled = settingsObj.optBoolean(
                            KEY_SKIP_SILENCE_ENABLED,
                            defaults.skipSilenceEnabled,
                        ),
                        usbBitPerfectEnabled = settingsObj.optBoolean(
                            KEY_USB_BIT_PERFECT_ENABLED,
                            defaults.usbBitPerfectEnabled,
                        ),
                        sleepTimerFadeOut = settingsObj.optBoolean(
                            KEY_SLEEP_TIMER_FADE_OUT,
                            defaults.sleepTimerFadeOut,
                        ),
                        playbackSpeed = settingsObj.optDouble(
                            KEY_PLAYBACK_SPEED,
                            defaults.playbackSpeed.toDouble(),
                        ).toFloat(),
                        eqEnabled = settingsObj.optBoolean(KEY_EQ_ENABLED, defaults.eqEnabled),
                        eqPreset = settingsObj.optString(KEY_EQ_PRESET, defaults.eqPreset)
                            .ifBlank { defaults.eqPreset },
                        eqBandsDb = parsedBands,
                        eqStateJson = settingsObj.optString(KEY_EQ_STATE_JSON, ""),
                        customEqPresets = parsedCustomPresets,
                        deviceAutoEqEnabled = settingsObj.optBoolean(
                            KEY_DEVICE_AUTO_EQ_ENABLED,
                            defaults.deviceAutoEqEnabled,
                        ),
                        deviceEqProfiles = parsedDeviceProfiles,
                        autoplayEnabled = settingsObj.optBoolean(KEY_AUTOPLAY_ENABLED, defaults.autoplayEnabled),
                        shuffleEnabled = settingsObj.optBoolean(KEY_SHUFFLE_ENABLED, defaults.shuffleEnabled),
                        shuffledPlaylistIds = parseExactStringSet(settingsObj.optJSONArray(KEY_SHUFFLED_PLAYLIST_IDS)),
                        repeatMode = settingsObj.optInt(KEY_REPEAT_MODE, defaults.repeatMode),

                        lyricsBlurEnabled = settingsObj.optBoolean(
                            KEY_LYRICS_BLUR_ENABLED,
                            defaults.lyricsBlurEnabled,
                        ),
                        lyricsTranslationEnabled = settingsObj.optBoolean(
                            KEY_LYRICS_TRANSLATION_ENABLED,
                            defaults.lyricsTranslationEnabled,
                        ),
                        lyricsTranslationLang = settingsObj.optString(
                            KEY_LYRICS_TRANSLATION_LANG,
                            defaults.lyricsTranslationLang,
                        ).ifBlank { defaults.lyricsTranslationLang },
                        lyricsRomanizationEnabled = settingsObj.optBoolean(
                            KEY_LYRICS_ROMANIZATION_ENABLED,
                            defaults.lyricsRomanizationEnabled,
                        ),
                        lyricsOffsetMs = settingsObj.optLong(KEY_LYRICS_OFFSET_MS, defaults.lyricsOffsetMs),
                        prioritizeWordSync = settingsObj.optBoolean(
                            KEY_PRIORITIZE_WORD_SYNC,
                            defaults.prioritizeWordSync,
                        ),
                        lyricFontId = settingsObj.optString(KEY_LYRIC_FONT_ID, defaults.lyricFontId)
                            .ifBlank { defaults.lyricFontId },
                        lyricsProviderOrder = parseLyricsProviderOrderJsonArray(
                            settingsObj.optJSONArray(KEY_LYRICS_PROVIDER_ORDER),
                        ),

                        downloadQuality = parseEnum(
                            settingsObj.optString(KEY_DOWNLOAD_QUALITY),
                            defaults.downloadQuality,
                        ),
                        downloadIncludeJioSaavn = settingsObj.optBoolean(
                            KEY_DOWNLOAD_INCLUDE_JIOSAAVN,
                            defaults.downloadIncludeJioSaavn,
                        ),
                        downloadIncludeExtensions = settingsObj.optBoolean(
                            KEY_DOWNLOAD_INCLUDE_EXTENSIONS,
                            defaults.downloadIncludeExtensions,
                        ),
                        autoDownloadPlayedFlac = settingsObj.optBoolean(
                            KEY_AUTO_DOWNLOAD_PLAYED_FLAC,
                            defaults.autoDownloadPlayedFlac,
                        ),
                        autoUpgradeDownloadsToFlac = settingsObj.optBoolean(
                            KEY_AUTO_UPGRADE_DOWNLOADS_TO_FLAC,
                            defaults.autoUpgradeDownloadsToFlac,
                        ),
                        downloadStorageLocation = parseEnum(
                            settingsObj.optString(KEY_DOWNLOAD_STORAGE_LOCATION),
                            if (settingsObj.optBoolean(KEY_EXPORT_DOWNLOADS, defaults.exportDownloads)) {
                                DownloadStorageLocation.EXTERNAL
                            } else {
                                defaults.downloadStorageLocation
                            },
                        ),
                        wifiOnlyDownloads = settingsObj.optBoolean(
                            KEY_WIFI_ONLY_DOWNLOADS,
                            defaults.wifiOnlyDownloads,
                        ),
                        exportDownloads = settingsObj.optBoolean(KEY_EXPORT_DOWNLOADS, defaults.exportDownloads),
                        autoDownloadLiked = settingsObj.optBoolean(
                            KEY_AUTO_DOWNLOAD_LIKED,
                            defaults.autoDownloadLiked,
                        ),
                        downloadVideosIfAvailable = settingsObj.optBoolean(
                            KEY_DOWNLOAD_VIDEOS_IF_AVAILABLE,
                            defaults.downloadVideosIfAvailable,
                        ),
                        videoDownloadQuality = parseEnum(
                            settingsObj.optString(KEY_VIDEO_DOWNLOAD_QUALITY),
                            defaults.videoDownloadQuality,
                        ),
                        smartOfflineSyncEnabled = settingsObj.optBoolean(
                            KEY_SMART_OFFLINE_SYNC_ENABLED,
                            defaults.smartOfflineSyncEnabled,
                        ),
                        smartSyncPinnedPlaylists = settingsObj.optBoolean(
                            KEY_SMART_SYNC_PINNED_PLAYLISTS,
                            defaults.smartSyncPinnedPlaylists,
                        ),
                        smartSyncLikedSongs = settingsObj.optBoolean(
                            KEY_SMART_SYNC_LIKED_SONGS,
                            defaults.smartSyncLikedSongs,
                        ),
                        smartSyncWifiOnly = settingsObj.optBoolean(
                            KEY_SMART_SYNC_WIFI_ONLY,
                            defaults.smartSyncWifiOnly,
                        ),
                        smartSyncStorageLimitGb = settingsObj.optInt(
                            KEY_SMART_SYNC_STORAGE_LIMIT_GB,
                            defaults.smartSyncStorageLimitGb,
                        ).coerceIn(MIN_STORAGE_LIMIT_GB, MAX_STORAGE_LIMIT_GB),
                        smartSyncIntervalHours = sanitizeSmartSyncIntervalHours(
                            settingsObj.optInt(
                                KEY_SMART_SYNC_INTERVAL_HOURS,
                                defaults.smartSyncIntervalHours,
                            ),
                        ),
                        anonymousUsageStatsEnabled = settingsObj.optBoolean(
                            KEY_ANONYMOUS_USAGE_STATS_ENABLED,
                            defaults.anonymousUsageStatsEnabled,
                        ),

                        hideStatusBarInPlayer = settingsObj.optBoolean(
                            KEY_HIDE_STATUS_BAR_IN_PLAYER,
                            defaults.hideStatusBarInPlayer,
                        ),
                        hideSongStatus = settingsObj.optBoolean(KEY_HIDE_SONG_STATUS, defaults.hideSongStatus),
                        stopMusicOnClose = settingsObj.optBoolean(KEY_STOP_MUSIC_ON_CLOSE, defaults.stopMusicOnClose),
                        showNerdStats = settingsObj.optBoolean(KEY_SHOW_NERD_STATS, defaults.showNerdStats),
                        jioSaavnEnabled = settingsObj.optBoolean(KEY_JIOSAAVN_ENABLED, defaults.jioSaavnEnabled),
                        personalOnlyMode = settingsObj.optBoolean(KEY_PERSONAL_ONLY_MODE, defaults.personalOnlyMode),
                        localMusicEnabled = settingsObj.optBoolean(
                            KEY_LOCAL_MUSIC_ENABLED,
                            defaults.localMusicEnabled,
                        ),
                        excludeNonMusicAudio = settingsObj.optBoolean(
                            KEY_EXCLUDE_NON_MUSIC_AUDIO,
                            defaults.excludeNonMusicAudio,
                        ),
                        localMusicMinDurationSecs = settingsObj.optInt(
                            KEY_LOCAL_MUSIC_MIN_DURATION_SECS,
                            defaults.localMusicMinDurationSecs,
                        ),
                        localMusicFolders = parseStringSet(settingsObj.optJSONArray(KEY_LOCAL_MUSIC_FOLDERS)),
                        attributePersonalToYtm = settingsObj.optBoolean(
                            KEY_ATTRIBUTE_PERSONAL_TO_YTM,
                            defaults.attributePersonalToYtm,
                        ),
                        suppressVideoAudioQualityWarning = settingsObj.optBoolean(
                            KEY_SUPPRESS_VIDEO_AUDIO_WARNING,
                            defaults.suppressVideoAudioQualityWarning,
                        ),
                        videoQuality = parseEnum(
                            settingsObj.optString(KEY_VIDEO_QUALITY),
                            defaults.videoQuality,
                        ),
                        discordRpcEnabled = settingsObj.optBoolean(
                            KEY_DISCORD_RPC_ENABLED,
                            defaults.discordRpcEnabled,
                        ),
                        discordAppId = DiscordApplication.DEFAULT_APP_ID,
                        discordActivityType = parseEnum(
                            settingsObj.optString(KEY_DISCORD_ACTIVITY_TYPE),
                            defaults.discordActivityType,
                        ),
                        discordShowTimestamps = settingsObj.optBoolean(
                            KEY_DISCORD_SHOW_TIMESTAMPS,
                            defaults.discordShowTimestamps,
                        ),
                        discordShowArtwork = settingsObj.optBoolean(
                            KEY_DISCORD_SHOW_ARTWORK,
                            defaults.discordShowArtwork,
                        ),
                        discordShowButtons = settingsObj.optBoolean(
                            KEY_DISCORD_SHOW_BUTTONS,
                            defaults.discordShowButtons,
                        ),
                        connectEnabled = settingsObj.optBoolean(KEY_CONNECT_ENABLED, defaults.connectEnabled),
                        connectDeviceName = settingsObj.optString(
                            KEY_CONNECT_DEVICE_NAME,
                            defaults.connectDeviceName,
                        ),
                        lastFmEnabled = settingsObj.optBoolean(KEY_LASTFM_ENABLED, defaults.lastFmEnabled),
                        listenBrainzEnabled = settingsObj.optBoolean(
                            KEY_LISTENBRAINZ_ENABLED,
                            defaults.listenBrainzEnabled,
                        ),
                    ),
                )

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
                discordAppId = DiscordApplication.DEFAULT_APP_ID,
                connectDeviceName = normalizeConnectDeviceName(state.connectDeviceName),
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

        internal fun normalizeConnectDeviceName(raw: String?): String =
            raw?.trim()?.takeIf { it.isNotEmpty() }?.take(64) ?: DEFAULT_CONNECT_DEVICE_NAME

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
        internal const val DEFAULT_CONNECT_DEVICE_NAME = "Sonata Android"
        internal const val DEFAULT_LYRIC_FONT_ID = "system"
        internal val DEFAULT_LYRICS_PROVIDER_ORDER: List<String> = listOf(
            "netease",
            "lrclib",
            "lrcred",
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
        internal const val MAX_USER_DISPLAY_NAME_LENGTH = 48
        private const val MAX_LYRIC_FONT_ID_LENGTH = 64

        private const val BACKUP_APP_ID = "sonata"
        private const val BACKUP_SCHEMA_VERSION = 1
        private const val BACKUP_KEY_APP = "app"
        private const val BACKUP_KEY_SCHEMA = "schemaVersion"
        private const val BACKUP_KEY_EXPORTED_AT_MS = "exportedAtMs"
        private const val BACKUP_KEY_SETTINGS = "settings"
        private const val BACKUP_KEY_TRACK_OFFSETS = "trackLyricOffsets"

        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        private const val KEY_USER_DISPLAY_NAME = "user_display_name"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_DESIGN_THEME = "design_theme"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_WIDGET_THEME = "widget_theme"
        private const val KEY_MATERIAL_DYNAMIC_COLOR = "material_dynamic_color"
        private const val KEY_LIQUID_GLASS_ENABLED = "liquid_glass_enabled"
        private const val KEY_GLASS_PERFORMANCE = "glass_performance"
        private const val KEY_REDUCE_DYNAMIC_BLUR = "reduce_dynamic_blur"
        private const val KEY_REDUCE_ANIMATION = "reduce_animation"
        private const val KEY_ANIMATED_ARTWORK = "animated_artwork"
        private const val KEY_ANIMATED_ARTWORK_CELLULAR = "animated_artwork_cellular"
        private const val KEY_ARTWORK_TINTED_PAGES = "artwork_tinted_pages"
        private const val KEY_FULL_SCREEN_COVER_ART = "full_screen_cover_art"
        private const val KEY_FULL_SCREEN_DETAIL_COVER = "full_screen_detail_cover"
        private const val KEY_SHOW_TOTAL_DURATION = "show_total_duration"
        private const val KEY_HIDE_LYRICS_PREVIEW = "hide_lyrics_preview"
        private const val KEY_PLAYER_BACKDROP_MODE = "player_backdrop_mode"
        private const val KEY_FPS_LIMIT = "fps_limit"

        private const val KEY_HIDE_RECENTS = "hide_recents"
        private const val KEY_HIDE_TOP_PICKS = "hide_top_picks"
        private const val KEY_HIDE_HOME_MOODS = "hide_home_moods"
        private const val KEY_HIDE_HOME_VIDEOS = "hide_home_videos"
        private const val KEY_SQUARE_VIDEO_THUMBNAILS = "square_video_thumbnails"

        private const val KEY_AUDIO_QUALITY = "audio_quality"
        private const val KEY_PREFER_HIGH_QUALITY = "prefer_high_quality"
        private const val KEY_GAPLESS_ENABLED = "gapless_enabled"
        private const val KEY_CROSSFADE_ENABLED = "crossfade_enabled"
        private const val KEY_CROSSFADE_SECONDS = "crossfade_seconds"
        private const val KEY_AUTOMIX_ENABLED = "automix_enabled"
        private const val KEY_NORMALIZATION_MODE = "normalization_mode"
        private const val KEY_LOUDNESS_NORM_ENABLED = "loudness_norm_enabled"
        private const val KEY_SKIP_SILENCE_ENABLED = "skip_silence_enabled"
        private const val KEY_USB_BIT_PERFECT_ENABLED = "usb_bit_perfect_enabled"
        private const val KEY_SLEEP_TIMER_FADE_OUT = "sleep_timer_fade_out"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_EQ_ENABLED = "eq_enabled"
        private const val KEY_EQ_PRESET = "eq_preset"
        private const val KEY_EQ_BANDS_DB = "eq_bands_db"
        private const val KEY_EQ_STATE_JSON = "eq_state_json"
        private const val KEY_CUSTOM_EQ_PRESETS = "custom_eq_presets"
        private const val KEY_DEVICE_AUTO_EQ_ENABLED = "device_auto_eq_enabled"
        private const val KEY_DEVICE_EQ_PROFILES = "device_eq_profiles"
        private const val KEY_AUTOPLAY_ENABLED = "autoplay_enabled"
        private const val KEY_SHUFFLE_ENABLED = "shuffle_enabled"
        private const val KEY_SHUFFLED_PLAYLIST_IDS = "shuffled_playlist_ids"
        private const val KEY_REPEAT_MODE = "repeat_mode"

        private const val KEY_LYRICS_BLUR_ENABLED = "lyrics_blur_enabled"
        private const val KEY_LYRICS_TRANSLATION_ENABLED = "lyrics_translation_enabled"
        const val LYRICS_TRANSLATION_LANG_AUTO = "auto"
        private const val KEY_LYRICS_TRANSLATION_LANG = "lyrics_translation_lang"
        private const val KEY_LYRICS_TRANSLATION_LANG_CUSTOM = "lyrics_translation_lang_custom"
        private const val KEY_LYRICS_ROMANIZATION_ENABLED = "lyrics_romanization_enabled"
        private const val KEY_LYRICS_OFFSET_MS = "lyrics_offset_ms"
        private const val KEY_PRIORITIZE_WORD_SYNC = "prioritize_word_sync"
        private const val KEY_LYRIC_FONT_ID = "lyric_font_id"
        private const val KEY_LYRICS_PROVIDER_ORDER = "lyrics_provider_order"

        private const val KEY_DOWNLOAD_QUALITY = "download_quality"
        private const val KEY_DOWNLOAD_INCLUDE_JIOSAAVN = "download_include_jiosaavn"
        private const val KEY_DOWNLOAD_INCLUDE_EXTENSIONS = "download_include_extensions"
        private const val KEY_AUTO_DOWNLOAD_PLAYED_FLAC = "auto_download_played_flac"
        private const val KEY_AUTO_UPGRADE_DOWNLOADS_TO_FLAC = "auto_upgrade_downloads_to_flac"
        private const val KEY_DOWNLOAD_STORAGE_LOCATION = "download_storage_location"
        private const val KEY_WIFI_ONLY_DOWNLOADS = "wifi_only_downloads"
        private const val KEY_EXPORT_DOWNLOADS = "export_downloads"
        private const val KEY_AUTO_DOWNLOAD_LIKED = "auto_download_liked"
        private const val KEY_DOWNLOAD_VIDEOS_IF_AVAILABLE = "download_videos_if_available"
        private const val KEY_VIDEO_DOWNLOAD_QUALITY = "video_download_quality"
        private const val KEY_SMART_OFFLINE_SYNC_ENABLED = "smart_offline_sync_enabled"
        private const val KEY_SMART_SYNC_PINNED_PLAYLISTS = "smart_sync_pinned_playlists"
        private const val KEY_SMART_SYNC_LIKED_SONGS = "smart_sync_liked_songs"
        private const val KEY_SMART_SYNC_WIFI_ONLY = "smart_sync_wifi_only"
        private const val KEY_SMART_SYNC_STORAGE_LIMIT_GB = "smart_sync_storage_limit_gb"
        private const val KEY_SMART_SYNC_INTERVAL_HOURS = "smart_sync_interval_hours"
        private const val KEY_ANONYMOUS_USAGE_STATS_ENABLED = "anonymous_usage_stats_enabled"

        private const val KEY_HIDE_STATUS_BAR_IN_PLAYER = "hide_status_bar_in_player"
        private const val KEY_HIDE_SONG_STATUS = "hide_song_status"
        private const val KEY_STOP_MUSIC_ON_CLOSE = "stop_music_on_close"
        private const val KEY_SHOW_NERD_STATS = "show_nerd_stats"
        private const val KEY_JIOSAAVN_ENABLED = "jiosaavn_enabled"
        private const val KEY_PERSONAL_ONLY_MODE = "personal_only_mode"
        private const val KEY_LOCAL_MUSIC_ENABLED = "local_music_enabled"
        private const val KEY_EXCLUDE_NON_MUSIC_AUDIO = "exclude_non_music_audio"
        private const val KEY_LOCAL_MUSIC_MIN_DURATION_SECS = "local_music_min_duration_secs"
        private const val KEY_LOCAL_MUSIC_FOLDERS = "local_music_folders"
        private const val KEY_ATTRIBUTE_PERSONAL_TO_YTM = "attribute_personal_to_ytm"
        private const val KEY_SUPPRESS_VIDEO_AUDIO_WARNING = "suppress_video_audio_warning"
        private const val KEY_VIDEO_QUALITY = "video_quality"

        private const val KEY_DISCORD_RPC_ENABLED = "discord_rpc_enabled"
        private const val KEY_DISCORD_APP_ID = "discord_app_id"
        private const val KEY_DISCORD_ACTIVITY_TYPE = "discord_activity_type"
        private const val KEY_DISCORD_SHOW_TIMESTAMPS = "discord_show_timestamps"
        private const val KEY_DISCORD_SHOW_ARTWORK = "discord_show_artwork"
        private const val KEY_DISCORD_SHOW_BUTTONS = "discord_show_buttons"

        private const val KEY_CONNECT_ENABLED = "connect_enabled"
        private const val KEY_CONNECT_DEVICE_NAME = "connect_device_name"
        private const val KEY_LASTFM_ENABLED = "lastfm_enabled"
        private const val KEY_LISTENBRAINZ_ENABLED = "listenbrainz_enabled"

        private const val KEY_TRACK_LYRIC_OFFSETS = "track_lyric_offsets"

        internal fun formatBackupJson(
            current: SonataSettingsState,
            offsets: Map<String, Long>,
            exportedAtMs: Long = System.currentTimeMillis(),
        ): String {
            val settingsObj = JSONObject().apply {
                put(KEY_ONBOARDING_COMPLETED, current.onboardingCompleted)
                put(KEY_USER_DISPLAY_NAME, current.userDisplayName)
                put(KEY_APP_LANGUAGE, current.appLanguage.name)
                put(KEY_DESIGN_THEME, current.designTheme.name)
                put(KEY_THEME_MODE, current.themeMode.name)
                put(KEY_WIDGET_THEME, current.widgetTheme.name)
                put(KEY_MATERIAL_DYNAMIC_COLOR, current.materialDynamicColor)
                put(KEY_LIQUID_GLASS_ENABLED, current.liquidGlassEnabled)
                put(KEY_GLASS_PERFORMANCE, current.glassPerformance)
                put(KEY_REDUCE_DYNAMIC_BLUR, current.reduceDynamicBlur)
                put(KEY_REDUCE_ANIMATION, current.reduceAnimation)
                put(KEY_ANIMATED_ARTWORK, current.animatedArtwork)
                put(KEY_ANIMATED_ARTWORK_CELLULAR, current.animatedArtworkCellular)
                put(KEY_ARTWORK_TINTED_PAGES, current.artworkTintedPages)
                put(KEY_FULL_SCREEN_COVER_ART, current.fullScreenCoverArt)
                put(KEY_FULL_SCREEN_DETAIL_COVER, current.fullScreenDetailCover)
                put(KEY_SHOW_TOTAL_DURATION, current.showTotalDuration)
                put(KEY_HIDE_LYRICS_PREVIEW, current.hideLyricsPreview)
                put(KEY_PLAYER_BACKDROP_MODE, current.playerBackdropMode.name)
                put(KEY_FPS_LIMIT, current.fpsLimit)

                put(KEY_HIDE_RECENTS, current.hideRecents)
                put(KEY_HIDE_TOP_PICKS, current.hideTopPicks)
                put(KEY_HIDE_HOME_MOODS, current.hideHomeMoods)
                put(KEY_HIDE_HOME_VIDEOS, current.hideHomeVideos)
                put(KEY_SQUARE_VIDEO_THUMBNAILS, current.squareVideoThumbnails)

                put(KEY_AUDIO_QUALITY, current.audioQuality.name)
                put(KEY_PREFER_HIGH_QUALITY, current.preferHighQuality)
                put(KEY_GAPLESS_ENABLED, current.gaplessEnabled)
                put(KEY_CROSSFADE_ENABLED, current.crossfadeEnabled)
                put(KEY_CROSSFADE_SECONDS, current.crossfadeSeconds)
                put(KEY_AUTOMIX_ENABLED, current.automixEnabled)
                put(KEY_NORMALIZATION_MODE, current.normalizationMode.id)
                put(KEY_LOUDNESS_NORM_ENABLED, current.loudnessNormEnabled)
                put(KEY_SKIP_SILENCE_ENABLED, current.skipSilenceEnabled)
                put(KEY_USB_BIT_PERFECT_ENABLED, current.usbBitPerfectEnabled)
                put(KEY_SLEEP_TIMER_FADE_OUT, current.sleepTimerFadeOut)
                put(KEY_PLAYBACK_SPEED, current.playbackSpeed.toDouble())
                put(KEY_EQ_ENABLED, current.eqEnabled)
                put(KEY_EQ_PRESET, current.eqPreset)
                put(KEY_EQ_BANDS_DB, JSONArray().apply { current.eqBandsDb.forEach { put(it.toDouble()) } })
                put(KEY_EQ_STATE_JSON, current.eqStateJson)
                put(KEY_CUSTOM_EQ_PRESETS, encodeCustomEqPresetsJsonArray(current.customEqPresets))
                put(KEY_DEVICE_AUTO_EQ_ENABLED, current.deviceAutoEqEnabled)
                put(KEY_DEVICE_EQ_PROFILES, encodeDeviceEqProfilesJsonObject(current.deviceEqProfiles))
                put(KEY_AUTOPLAY_ENABLED, current.autoplayEnabled)
                put(KEY_SHUFFLE_ENABLED, current.shuffleEnabled)
                put(KEY_SHUFFLED_PLAYLIST_IDS, JSONArray().apply { current.shuffledPlaylistIds.forEach { put(it) } })
                put(KEY_REPEAT_MODE, current.repeatMode)

                put(KEY_LYRICS_BLUR_ENABLED, current.lyricsBlurEnabled)
                put(KEY_LYRICS_TRANSLATION_ENABLED, current.lyricsTranslationEnabled)
                put(KEY_LYRICS_TRANSLATION_LANG, current.lyricsTranslationLang)
                put(KEY_LYRICS_ROMANIZATION_ENABLED, current.lyricsRomanizationEnabled)
                put(KEY_LYRICS_OFFSET_MS, current.lyricsOffsetMs)
                put(KEY_PRIORITIZE_WORD_SYNC, current.prioritizeWordSync)
                put(KEY_LYRIC_FONT_ID, current.lyricFontId)
                put(
                    KEY_LYRICS_PROVIDER_ORDER,
                    JSONArray().apply { sanitizeLyricsProviderOrder(current.lyricsProviderOrder).forEach { put(it) } },
                )

                put(KEY_DOWNLOAD_QUALITY, current.downloadQuality.name)
                put(KEY_DOWNLOAD_INCLUDE_JIOSAAVN, current.downloadIncludeJioSaavn)
                put(KEY_DOWNLOAD_INCLUDE_EXTENSIONS, current.downloadIncludeExtensions)
                put(KEY_AUTO_DOWNLOAD_PLAYED_FLAC, current.autoDownloadPlayedFlac)
                put(KEY_AUTO_UPGRADE_DOWNLOADS_TO_FLAC, current.autoUpgradeDownloadsToFlac)
                put(KEY_DOWNLOAD_STORAGE_LOCATION, current.downloadStorageLocation.name)
                put(KEY_WIFI_ONLY_DOWNLOADS, current.wifiOnlyDownloads)
                put(KEY_EXPORT_DOWNLOADS, current.exportDownloads)
                put(KEY_AUTO_DOWNLOAD_LIKED, current.autoDownloadLiked)
                put(KEY_DOWNLOAD_VIDEOS_IF_AVAILABLE, current.downloadVideosIfAvailable)
                put(KEY_VIDEO_DOWNLOAD_QUALITY, current.videoDownloadQuality.name)
                put(KEY_SMART_OFFLINE_SYNC_ENABLED, current.smartOfflineSyncEnabled)
                put(KEY_SMART_SYNC_PINNED_PLAYLISTS, current.smartSyncPinnedPlaylists)
                put(KEY_SMART_SYNC_LIKED_SONGS, current.smartSyncLikedSongs)
                put(KEY_SMART_SYNC_WIFI_ONLY, current.smartSyncWifiOnly)
                put(
                    KEY_SMART_SYNC_STORAGE_LIMIT_GB,
                    current.smartSyncStorageLimitGb.coerceIn(MIN_STORAGE_LIMIT_GB, MAX_STORAGE_LIMIT_GB),
                )
                put(
                    KEY_SMART_SYNC_INTERVAL_HOURS,
                    sanitizeSmartSyncIntervalHours(current.smartSyncIntervalHours),
                )
                put(KEY_ANONYMOUS_USAGE_STATS_ENABLED, current.anonymousUsageStatsEnabled)

                put(KEY_HIDE_STATUS_BAR_IN_PLAYER, current.hideStatusBarInPlayer)
                put(KEY_HIDE_SONG_STATUS, current.hideSongStatus)
                put(KEY_STOP_MUSIC_ON_CLOSE, current.stopMusicOnClose)
                put(KEY_SHOW_NERD_STATS, current.showNerdStats)
                put(KEY_JIOSAAVN_ENABLED, current.jioSaavnEnabled)
                put(KEY_PERSONAL_ONLY_MODE, current.personalOnlyMode)
                put(KEY_LOCAL_MUSIC_ENABLED, current.localMusicEnabled)
                put(KEY_EXCLUDE_NON_MUSIC_AUDIO, current.excludeNonMusicAudio)
                put(KEY_LOCAL_MUSIC_MIN_DURATION_SECS, current.localMusicMinDurationSecs)
                put(KEY_LOCAL_MUSIC_FOLDERS, JSONArray().apply { current.localMusicFolders.forEach { put(it) } })
                put(KEY_ATTRIBUTE_PERSONAL_TO_YTM, current.attributePersonalToYtm)
                put(KEY_SUPPRESS_VIDEO_AUDIO_WARNING, current.suppressVideoAudioQualityWarning)
                put(KEY_VIDEO_QUALITY, current.videoQuality.name)
                put(KEY_DISCORD_RPC_ENABLED, current.discordRpcEnabled)
                put(KEY_DISCORD_APP_ID, DiscordApplication.DEFAULT_APP_ID)
                put(KEY_DISCORD_ACTIVITY_TYPE, current.discordActivityType.name)
                put(KEY_DISCORD_SHOW_TIMESTAMPS, current.discordShowTimestamps)
                put(KEY_DISCORD_SHOW_ARTWORK, current.discordShowArtwork)
                put(KEY_DISCORD_SHOW_BUTTONS, current.discordShowButtons)
                put(KEY_CONNECT_ENABLED, current.connectEnabled)
                put(KEY_CONNECT_DEVICE_NAME, current.connectDeviceName)
                put(KEY_LASTFM_ENABLED, current.lastFmEnabled)
                put(KEY_LISTENBRAINZ_ENABLED, current.listenBrainzEnabled)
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
    }
}
