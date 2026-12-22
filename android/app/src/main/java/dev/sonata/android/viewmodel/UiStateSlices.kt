/*
 * Focused immutable domain StateFlow slices replacing the monolithic 105-field SonataUiState.
 * Collecting narrow slices at leaf composables prevents unrelated updates (search text, status line,
 * download progress, lyrics, or stats) from invalidating the root SonataApp tree.
 */
package dev.sonata.android.viewmodel

import androidx.compose.runtime.Immutable
import androidx.media3.common.Player
import dev.sonata.android.AndroidTab
import dev.sonata.android.PinnedCollectionEntry
import dev.sonata.android.ServerSourceSummary
import dev.sonata.android.data.LocalMusicLibrary
import dev.sonata.android.ui.screens.ServerDiagnosticState
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidModelAnalysisCounts
import uniffi.sonata_android.AndroidHfModelStatus
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidLastFmConfig
import uniffi.sonata_android.AndroidListenBrainzConfig
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidMoodCategory
import uniffi.sonata_android.AndroidMoodChip
import uniffi.sonata_android.AndroidMusicVideoCandidate
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidProviderAccountStatus
import uniffi.sonata_android.AndroidProviderCapabilities
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSearchResult
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTasteClusterSummary
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidUpdateInfo
import uniffi.sonata_android.AndroidVideoQualityStream

@Immutable
data class AppNavigationUiState(
    val activeTab: AndroidTab = AndroidTab.Home,
    val personalOnlyMode: Boolean = false,
    val showLoginSheet: Boolean = false,
    val showProviderSignInPicker: Boolean = false,
    val showSettingsSheet: Boolean = false,
    val showServersSheet: Boolean = false,
    val showStatsScreen: Boolean = false,
)

@Immutable
data class PlaybackUiState(
    val queue: List<AndroidTrack> = emptyList(),
    val originalQueue: List<AndroidTrack> = emptyList(),
    val queueIndex: Int = -1,
    val activeTrack: AndroidTrack? = null,
    val streamBadge: String = "",
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isUpgradingQuality: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val shuffleEnabled: Boolean = false,
    val shuffledPlaylistIds: Set<String> = emptySet(),
    val preferHighQuality: Boolean = true,
    val animatedArtwork: Boolean = true,
    val gaplessEnabled: Boolean = true,
    val crossfadeEnabled: Boolean = false,
    val crossfadeSeconds: Int = 4,
    val automixEnabled: Boolean = false,
) {
    val hasNext: Boolean
        get() = queue.isNotEmpty() && (
            repeatMode == Player.REPEAT_MODE_ALL ||
                (queueIndex in 0 until queue.lastIndex)
            )

    val hasPreviousInQueue: Boolean
        get() = activeTrack != null && (
            repeatMode == Player.REPEAT_MODE_ALL ||
                queueIndex > 0
            )

    fun hasPrevious(positionMs: Long): Boolean =
        activeTrack != null && (positionMs > 3_000L || hasPreviousInQueue)
}

@Immutable
data class LyricsProviderResult(
    val providerId: String,
    val providerName: String,
    val lines: List<AndroidLyricLine>,
    val isSynced: Boolean,
    val isWordSynced: Boolean,
)

@Immutable
data class LyricsUiState(
    val lyrics: List<AndroidLyricLine> = emptyList(),
    val lyricsLoading: Boolean = false,
    val lyricsUnavailable: Boolean = false,
    val showLyrics: Boolean = false,
    val trackId: String? = null,
    val lyricsProviders: List<LyricsProviderResult> = emptyList(),
    val activeLyricsProviderId: String? = null,
    val isLoadingLyricsProviders: Boolean = false,
    val lyricsAlignedByVerse: Boolean = false,
) {
    val activeProvider: LyricsProviderResult?
        get() = lyricsProviders.firstOrNull { it.providerId == activeLyricsProviderId }
            ?: lyricsProviders.firstOrNull()
}

internal fun hasSyncedTimestamps(lines: List<AndroidLyricLine>): Boolean =
    lines.isNotEmpty() &&
        lines.none { it.timeSecs < 0.0 } &&
        lines.any { it.timeSecs > 0.0 || it.words.any { w -> w.startSecs > 0.0 } } &&
        (lines.size < 2 || lines.map { (it.timeSecs * 100.0).toLong() }.distinct().size >= 2)

internal fun hasWordSyncTimestamps(lines: List<AndroidLyricLine>): Boolean =
    hasSyncedTimestamps(lines) && lines.any { it.words.isNotEmpty() }

internal fun LyricsProviderResult.syncRank(): Int = when {
    isWordSynced -> 3
    isSynced -> 2
    lines.isNotEmpty() -> 1
    else -> 0
}

/**
 * Deduplicates non-empty provider candidates by [LyricsProviderResult.providerId] (keeping the
 * highest-sync / richest candidate per provider) and sorts best-first:
 * word-synced -> line-synced -> plain, preserving original backend order within the same tier.
 */
internal fun normalizeLyricsProviderResults(
    candidates: List<LyricsProviderResult>,
): List<LyricsProviderResult> {
    if (candidates.isEmpty()) return emptyList()
    val byId = LinkedHashMap<String, LyricsProviderResult>()
    for (candidate in candidates) {
        val id = candidate.providerId.trim()
        if (id.isEmpty() || candidate.lines.isEmpty()) continue
        val cleaned = candidate.copy(
            providerId = id,
            providerName = candidate.providerName.trim().ifBlank { id },
            isSynced = candidate.isSynced || hasSyncedTimestamps(candidate.lines),
            isWordSynced = candidate.isWordSynced || hasWordSyncTimestamps(candidate.lines),
        )
        val existing = byId[id]
        if (existing == null ||
            cleaned.syncRank() > existing.syncRank() ||
            (cleaned.syncRank() == existing.syncRank() && cleaned.lines.size > existing.lines.size)
        ) {
            byId[id] = cleaned
        }
    }
    return byId.values
        .withIndex()
        .sortedWith(compareByDescending<IndexedValue<LyricsProviderResult>> { it.value.syncRank() }.thenBy { it.index })
        .map { it.value }
}

/**
 * Human-readable display name for canonical lyrics provider IDs.
 */
internal fun lyricsProviderDisplayName(providerId: String): String = when (providerId.trim().lowercase()) {
    "netease" -> "NetEase"
    "lrclib" -> "LRCLIB"
    "lrcred" -> "lrc.red"
    "unison" -> "Unison"
    "lrccx" -> "LrcAPI"
    "ttml" -> "TTML"
    "lyricsplus" -> "LyricsPlus"
    "betterlyrics" -> "BetterLyrics"
    "kugou" -> "KuGou"
    "qqmusic" -> "QQ Music"
    "megalobiz" -> "Megalobiz"
    "genius" -> "Genius"
    "lyricsovh" -> "Lyrics.ovh"
    "extension" -> "Extension"
    "server" -> "Server"
    "smb" -> "SMB"
    "ytmusic" -> "YouTube Music"
    else -> providerId.trim().ifBlank { "Lyrics" }
}

/**
 * Selects the highest-priority provider from [providers] according to [providerOrder].
 * Walks [providerOrder] from top to bottom (#1 -> #2 -> #3 ...): returns the first provider
 * that returned non-empty lyrics for the current track, falling back to best-synced if none matched.
 */
internal fun selectLyricsProviderByOrder(
    providers: List<LyricsProviderResult>,
    providerOrder: List<String>,
): LyricsProviderResult? {
    if (providers.isEmpty()) return null
    val usable = providers.filter { it.lines.isNotEmpty() }
    if (usable.isEmpty()) return null
    val bestTier = usable.filter { it.isWordSynced }
        .ifEmpty { usable.filter { it.isSynced } }
        .ifEmpty { usable }
    for (orderedId in providerOrder) {
        val clean = orderedId.trim()
        if (clean.isEmpty()) continue
        val match = bestTier.firstOrNull {
            it.providerId.equals(clean, ignoreCase = true)
        }
        if (match != null) return match
    }
    return bestTier.first()
}

/**
 * Auto-selects the user's preferred provider if it returned lyrics for the track,
 * otherwise selects by default priority order (NetEase first, then fallback chain).
 */
internal fun selectInitialLyricsProvider(
    providers: List<LyricsProviderResult>,
    preferredProviderId: String?,
    providerOrder: List<String> = dev.sonata.android.data.SonataPreferences.DEFAULT_LYRICS_PROVIDER_ORDER,
): LyricsProviderResult? {
    if (providers.isEmpty()) return null
    val cleanPreferred = preferredProviderId?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanPreferred != null) {
        providers.firstOrNull { it.providerId.equals(cleanPreferred, ignoreCase = true) }?.let { return it }
    }
    return selectLyricsProviderByOrder(providers, providerOrder)
}

@Immutable
data class VideoModeUiState(
    val musicVideoCandidate: AndroidMusicVideoCandidate? = null,
    val videoModeEnabled: Boolean = false,
    val videoFullscreen: Boolean = false,
    val videoLoading: Boolean = false,
    val availableVideoQualities: List<AndroidVideoQualityStream> = emptyList(),
    val activeVideoQualityLabel: String = "",
    val activeVideoQualityHeight: Int = 0,
)

@Immutable
data class SearchExtensionProvider(
    val id: String,
    val displayName: String,
)

@Immutable
data class SearchUiState(
    val query: String = "",
    val loading: Boolean = false,
    val tracks: List<AndroidTrack> = emptyList(),
    val catalogCards: List<AndroidHomeCard> = emptyList(),
    val listTitle: String = "",
    val recentSearches: List<String> = emptyList(),
    val serverSearchResult: AndroidServerSearchResult? = null,
    val serverSearchLoading: Boolean = false,
    val availableExtensionProviders: List<SearchExtensionProvider> = emptyList(),
    val selectedExtensionProviderId: String? = null,
    val extensionSearchError: String? = null,
)

@Immutable
data class HomeExploreUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val shelves: List<AndroidHomeShelf> = emptyList(),
    val exploreShelves: List<AndroidHomeShelf> = emptyList(),
    val moodCategories: List<AndroidMoodCategory> = emptyList(),
    val homeMoodChips: List<AndroidMoodChip> = emptyList(),
    val selectedHomeMoodParams: String? = null,
    val moodCategoryTitle: String? = null,
    val moodCategoryShelves: List<AndroidHomeShelf> = emptyList(),
    val moodCategoryLoading: Boolean = false,
    val radioMixShelves: List<AndroidHomeShelf> = emptyList(),
    val tracks: List<AndroidTrack> = emptyList(),
)

@Immutable
data class PersonalMixesUiState(
    val mixes: List<uniffi.sonata_android.AndroidPersonalMix> = emptyList(),
    val loading: Boolean = false,
    val refreshingMixId: String? = null,
    val exclusions: List<uniffi.sonata_android.AndroidMixExclusion> = emptyList(),
    val historyPaused: Boolean = false,
    val savingMixId: String? = null,
    val savedMixIds: Set<String> = emptySet(),
)

@Immutable
data class LibraryUiState(
    val playlists: List<AndroidPlaylist> = emptyList(),
    val savedAlbums: List<AndroidHomeCard> = emptyList(),
    val followedArtists: List<AndroidHomeCard> = emptyList(),
    val personalPlaylists: List<AndroidPersonalPlaylist> = emptyList(),
    val pinnedCollections: List<PinnedCollectionEntry> = emptyList(),
    val savedExternalPlaylistIds: Set<String> = emptySet(),
    val ownedPlaylistIds: Set<String> = emptySet(),
    val lastPlayedTracks: List<AndroidTrack> = emptyList(),
    val recentArtistCards: List<AndroidHomeCard> = emptyList(),
    val likedTrackIds: Set<String> = emptySet(),
    val dislikedTrackIds: Set<String> = emptySet(),
    val dislikedTracks: List<AndroidTrack> = emptyList(),
    val subscribedArtistIds: Set<String> = emptySet(),
    val addToPlaylistTargets: List<AndroidTrack> = emptyList(),
    val addToPlaylistExistingIds: Set<String> = emptySet(),
    val addToPlaylistStatus: String? = null,
    val addToPlaylistStatusIsError: Boolean = false,
)

@Immutable
data class CollectionDetailUiState(
    val collectionBrowseId: String? = null,
    val collectionTitle: String? = null,
    val collectionCoverUrl: String? = null,
    val collectionSubtitle: String? = null,
    val collectionKindLabel: String? = null,
    val collectionYear: String? = null,
    val collectionTracks: List<AndroidTrack> = emptyList(),
    val loading: Boolean = false,
    val artistPage: AndroidArtistPage? = null,
    val artistLoading: Boolean = false,
)

@Immutable
data class ServersSourcesUiState(
    val servers: List<AndroidServerProfile> = emptyList(),
    val serverDiagnostics: Map<String, ServerDiagnosticState> = emptyMap(),
    val serverSourceSnapshots: Map<String, ServerSourceSummary> = emptyMap(),
    val personalOnlyMode: Boolean = false,
    val localMusicEnabled: Boolean = true,
    val attributePersonalToYtm: Boolean = false,
    val localMusicLibrary: LocalMusicLibrary = LocalMusicLibrary(),
    val localMusicLoading: Boolean = false,
)

fun AndroidCatalogProvider.toKey(): String = when (this) {
    AndroidCatalogProvider.YOU_TUBE_MUSIC -> "ytm"
    AndroidCatalogProvider.TIDAL -> "tidal"
    AndroidCatalogProvider.QOBUZ -> "qobuz"
    AndroidCatalogProvider.DEEZER -> "deezer"
}

fun AndroidCatalogProvider.displayName(): String = when (this) {
    AndroidCatalogProvider.YOU_TUBE_MUSIC -> "YouTube Music"
    AndroidCatalogProvider.TIDAL -> "Tidal"
    AndroidCatalogProvider.QOBUZ -> "Qobuz"
    AndroidCatalogProvider.DEEZER -> "Deezer"
}

fun defaultCapabilitiesFor(provider: AndroidCatalogProvider): AndroidProviderCapabilities {
    val isYtm = provider == AndroidCatalogProvider.YOU_TUBE_MUSIC
    return AndroidProviderCapabilities(
        supportsMusicVideo = isYtm,
        supportsRemoteHistory = isYtm || provider == AndroidCatalogProvider.DEEZER,
        supportsDislikes = isYtm,
        supportsPlaylistCoverUpload = isYtm,
        supportsExplicitSwitch = isYtm,
        supportsMoodChips = true,
        supportsRadioMixes = true,
    )
}

@Immutable
data class AuthUiState(
    val authInitialized: Boolean = false,
    val loginSubmitting: Boolean = false,
    val loginError: String? = null,
    val signedIn: Boolean = false,
    val accountProfile: AndroidAccountProfile? = null,
    val activeProvider: AndroidCatalogProvider = AndroidCatalogProvider.YOU_TUBE_MUSIC,
    val providerAccounts: List<AndroidProviderAccountStatus> = emptyList(),
    val capabilities: AndroidProviderCapabilities = defaultCapabilitiesFor(AndroidCatalogProvider.YOU_TUBE_MUSIC),
    val loginSheetProvider: AndroidCatalogProvider = AndroidCatalogProvider.YOU_TUBE_MUSIC,
)

@Immutable
sealed interface ScrobbleConnectionStatus {
    data object Idle : ScrobbleConnectionStatus
    data object Checking : ScrobbleConnectionStatus
    data class Connected(val username: String, val message: String = "") : ScrobbleConnectionStatus
    data class Error(val message: String) : ScrobbleConnectionStatus
}

@Immutable
data class EcosystemStatsUiState(
    val hfModelsStatus: List<AndroidHfModelStatus> = emptyList(),
    val modelAnalysisCounts: AndroidModelAnalysisCounts? = null,
    val tasteClusterSummary: AndroidTasteClusterSummary? = null,
    val statsWindow: AndroidStatsWindow = AndroidStatsWindow.WEEK,
    val statsSummary: AndroidStatsSummary? = null,
    val statsLoading: Boolean = false,
    val scrobbleConfig: AndroidScrobbleConfig = AndroidScrobbleConfig(
        lastfm = AndroidLastFmConfig(
            enabled = false,
            apiKey = "",
            apiSecret = "",
            sessionKey = "",
            username = "",
        ),
        listenbrainz = AndroidListenBrainzConfig(
            enabled = false,
            token = "",
            username = "",
        ),
    ),
    val listenBrainzStatus: ScrobbleConnectionStatus = ScrobbleConnectionStatus.Idle,
    val lastFmStatus: ScrobbleConnectionStatus = ScrobbleConnectionStatus.Idle,
    val liquidGlassEnabled: Boolean = true,
    val fpsLimit: Int = 60,
    val supports120Hz: Boolean = false,
)

@Immutable
data class UpdateUiState(
    val updateInfo: AndroidUpdateInfo? = null,
    val checkingUpdates: Boolean = false,
    val installedVersionName: String = "1.0.0",
    val showUpdateDialog: Boolean = false,
    val updateDownloading: Boolean = false,
    val updateDownloadProgress: Float? = null,
    val updateDownloadDetail: String = "",
    val updateError: String? = null,
    val downloadedUpdateApkPath: String? = null,
)
