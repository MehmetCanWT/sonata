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
import uniffi.sonata_android.AndroidAutomixModelsStatus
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
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSearchResult
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidUpdateInfo
import uniffi.sonata_android.AndroidVideoQualityStream

@Immutable
data class AppNavigationUiState(
    val activeTab: AndroidTab = AndroidTab.Home,
    val personalOnlyMode: Boolean = false,
    val showLoginSheet: Boolean = false,
    val showSettingsSheet: Boolean = false,
    val showServersSheet: Boolean = false,
    val showStatsScreen: Boolean = false,
    val showConnectSheet: Boolean = false,
)

@Immutable
data class PlaybackUiState(
    val queue: List<AndroidTrack> = emptyList(),
    val originalQueue: List<AndroidTrack> = emptyList(),
    val queueIndex: Int = -1,
    val activeTrack: AndroidTrack? = null,
    val isRemoteConnectActive: Boolean = false,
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
        get() = isRemoteConnectActive || (
            queue.isNotEmpty() && (
                repeatMode == Player.REPEAT_MODE_ALL ||
                    (queueIndex in 0 until queue.lastIndex)
                )
            )

    val hasPreviousInQueue: Boolean
        get() = activeTrack != null && (
            repeatMode == Player.REPEAT_MODE_ALL ||
                queueIndex > 0
            )

    fun hasPrevious(positionMs: Long): Boolean =
        isRemoteConnectActive || (activeTrack != null && (positionMs > 3_000L || hasPreviousInQueue))
}

@Immutable
data class LyricsUiState(
    val lyrics: List<AndroidLyricLine> = emptyList(),
    val lyricsLoading: Boolean = false,
    val lyricsUnavailable: Boolean = false,
    val showLyrics: Boolean = false,
    val trackId: String? = null,
)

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
data class LibraryUiState(
    val playlists: List<AndroidPlaylist> = emptyList(),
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
    val addToPlaylistStatus: String? = null,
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

@Immutable
data class AuthUiState(
    val authInitialized: Boolean = false,
    val loginSubmitting: Boolean = false,
    val loginError: String? = null,
    val signedIn: Boolean = false,
    val accountProfile: AndroidAccountProfile? = null,
)

@Immutable
data class EcosystemStatsUiState(
    val automixModelsStatus: AndroidAutomixModelsStatus? = null,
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
