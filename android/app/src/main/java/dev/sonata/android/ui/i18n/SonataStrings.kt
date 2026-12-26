package dev.sonata.android.ui.i18n

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import dev.sonata.android.data.AppLanguage
import java.util.Locale
import uniffi.sonata_android.AndroidHomeCardKind

data class CommonStrings(
    val tabHome: String,
    val tabExplore: String,
    val tabRadio: String,
    val tabLibrary: String,
    val tabSearch: String,
    val play: String,
    val pause: String,
    val shuffle: String,
    val radio: String,
    val save: String,
    val saved: String,
    val download: String,
    val downloaded: String,
    val share: String,
    val close: String,
    val cancel: String,
    val back: String,
    val clear: String,
    val done: String,
    val retry: String,
    val refresh: String,
    val seeAll: String,
    val signIn: String,
    val signOut: String,
    val account: String,
    val remove: String,
    val create: String,
    val ok: String,
    val reset: String,
    val off: String,
    val homeHeading: String,
    val exploreHeading: String,
    val radioHeading: String,
    val libraryHeading: String,
    val searchPlaceholder: String,
    val notSignedInStatus: String,
    val playSongsToBuildHistory: String,
    val noDownloadsYet: String,
    val noDownloadsHint: String,
    val playAll: String,
    val downloadAll: String,
    val removeDownload: String,
    val removeAllDownloads: String,
    val removePlaylistDownloads: String,
    val removedPlaylistDownloads: (Int) -> String,
    val topSongs: String,
    val releases: String,
    val fansMightLike: String,
    val aboutArtist: String,
    val subscribe: String,
    val subscribed: String,
    val addedArtistToast: (String) -> String,
    val removedArtistToast: (String) -> String,
    val emptyCollection: String,
    val newPlaylist: String,
    val createPlaylist: String,
    val editPlaylist: String,
    val deletePlaylist: String,
    val deletePlaylistConfirmTitle: String,
    val deletePlaylistConfirmMessage: (String) -> String,
    val deleteAction: String,
    val playlistDeletedStatus: (String) -> String,
    val failedDeletePlaylist: String,
    val playlistName: String,
    val playlistDescription: String,
    val playlistPrivacy: String,
    val privacyKeep: String,
    val privacyPrivate: String,
    val privacyUnlisted: String,
    val privacyPublic: String,
    val changeCover: String,
    val coverSelected: String,
    val saving: String,
    val editPlaylistHint: String,
    val updateAvailable: String,
    val downloadNow: String,
    val installNow: String,
    val later: String,
    val downloadingApk: String,
    val offlineLibrary: String,
    val offlinePlaylist: String,
    val artistDefault: String,
    val unknownArtist: String,
    val unknownAlbum: String,
    val variousArtists: String = "Various Artists",
    val unknownTrack: String,
    val badgeLocal: String,
    val nothingToUpdate: String,
    val signInToEditPlaylists: String,
    val selectAtLeastOnePlaylist: String,
    val playlistNameEmpty: String,
    val noProviderMatchFound: String,
    val failedUpdatePlaylist: String,
    val failedCreatePlaylist: String,
    val failedUploadCover: String,
    val updatedPlaylistAndCover: String,
    val updatedPlaylistCover: String,
    val updatedPlaylist: String,
    val addingToPlaylistStatus: String,
    val creatingPlaylistStatus: (String) -> String,
    val createdPlaylistStatus: (String) -> String,
    val addedSingleTrackToPlaylists: (String, Int) -> String,
    val addedTracksToPlaylistsCount: (Int, Int) -> String,
    val addedToSomePlaylists: (Int, Int) -> String,
    val alreadyInPlaylist: String,
    val alreadyAddedBadge: String,
    val couldNotAddToPlaylist: String,
    val removedFromPlaylistStatus: String,
    val couldNotRemoveFromPlaylist: String,
    val noTracksInCollection: (String) -> String,
    val loadingNamedStatus: (String) -> String,
    val openingNamedStatus: (String) -> String,
    val tracksInCollectionStatus: (Int, String) -> String,
    val offlineSongsCount: (Int) -> String,
    val offlinePlaylistSongsCount: (Int) -> String,
    val downloadedSongsCount: (Int) -> String,
    val pinned: String,
    val pinToLibrary: String,
    val unpinFromLibrary: String,
    val addToLibrary: String,
    val removeFromLibrary: String,
    val pinnedStatus: (String) -> String,
    val unpinnedStatus: (String) -> String,
    val addedToLibraryStatus: (String) -> String,
    val removedFromLibraryStatus: (String) -> String,
    val removeFromLastPlayed: String = "Remove from Last Played",
    val playing: String,
    val paused: String,
    val trackOptions: String,
    val clearSearch: String,
    val selectedTracks: String,
    val saveToPlaylists: String,
    val selected: String,
    val couldNotReadImage: String,
    val savedImageToGallery: String,
    val failedToSaveImage: String,
    val showLess: String,
    val showMore: String,
    val shareArtist: String,
    val playPopularTracks: String,
    val playSample: String,
    val following: String,
    val follow: String,
    val activeDownloadsHeader: (Int) -> String,
    val cancelDownload: String,
    val deleteDownload: String,
    val wifiOnlyChip: (Boolean) -> String,
    val tracksCountWithDuration: (Int, Long) -> String,
    val shareTrackCountBadge: (Int) -> String,
    val shareEyebrowSong: String,
    val shareEyebrowAlbum: String,
    val shareEyebrowPlaylist: String,
    val shareEyebrowArtist: String,
    val ytmWebViewRendererGoneTitle: String,
    val ytmWebViewRendererGoneBody: String,
    val ytmWebViewUnavailableTitle: String,
    val ytmWebViewUnavailableBody: String,
    val updateSignatureMismatch: String,
    val quickToggleGlass: String,
    val quickToggleMotionArt: String,
    val quickToggleLight: String,
    val quickToggleDark: String,
    val quickToggleAuto: String,
    val translationLangName: (String) -> String,
    val importPlaylist: String,
    val exportM3u8: String,
    val exportJson: String,
    val removeDuplicates: String,
    val playlistExported: (String, String) -> String,
    val playlistExportFailed: (String) -> String,
    val playlistImported: (String, Int) -> String,
    val playlistImportFailed: (String) -> String,
    val playlistImportTooLarge: String,
    val playlistDedupRemoved: (Int) -> String,
    val playlistDedupNone: String,
    val playlistDedupPersonalOnly: String,
    val importedPlaylistDefaultName: String,
)

data class FeedStrings(
    val topPicksForYou: String,
    val lastPlayed: String,
    val quickPicks: String,
    val recentSearches: String,
    val listeningHistory: String,
    val downloads: String,
    val playlists: String,
    val likedSongs: String,
    val dislikedSongs: String,
    val dislikedSongsSubtitle: String,
    val dislikedSongsEmpty: String,
    val reorderSongs: String,
    val doneReordering: String,
    val reorderHint: String,
    val moveUp: String,
    val moveDown: String,
    val albums: String,
    val artists: String,
    val songs: String,
    val samples: String,
    val videos: String,
    val signInBannerTitle: String,
    val signInBannerSubtitle: String,
    val recentSearchesSubtitle: String,
    val quickControls: String,
    val refreshHomeMixes: String,
    val curatedForYou: String,
    val discoveryStation: String,
    val myStation: String,
    val userStationSuffix: (String) -> String,
    val artistMixDefaultTitle: String,
    val artistMixFeaturing: (String) -> String,
    val artistMixDefaultSubtitle: String,
    val newReleaseEyebrow: String,
    val featuredPlaylistEyebrow: String,
    val featuredChartEyebrow: String,
    val updatedPlaylistEyebrow: String,
    val findYourMood: String,
    val yourPlaylists: String,
    val playlistLabel: String,
    val albumLabel: String,
    val singleLabel: String,
    val trackLabel: String,
    val radioMixEyebrow: String,
    val featuredMixes: String,
    val featuredStation: String,
    val artistAndTrackStations: String,
    val moodAndGenreStations: String,
    val artistRadioTitle: (String) -> String,
    val basedOnTrack: (String) -> String,
    val trendingViralHits: String,
    val recentlyPlayedFallback: String,
    val allMoodsAndGenres: String,
    val forgottenFavorites: String,
    val recommendedAlbums: String,
    val newReleases: String,
    val trending: String,
    val charts: String,
    val similarArtists: String,
    val fromYourLibrary: String,
    val mixedForYou: String,
    val shelfSignatureMixes: String,
    val fanCount: (String) -> String,
    val topArtists: String,
    val mostPlayedArtists: String,
    val topAlbums: String,
    val topPlaylists: String,
    val mostStreamed: String,
    val popular: String,
    val yourMix: String,
    val mixesAndStations: String,
    val deezerCurated: String,
    val qobuzCurated: String,
    val idealDiscography: String,
    val pressAwards: String,
    val freshPlaylists: String,
    val editorsPicks: String,
    val trendingPlaylists: String,
    val madeForYou: String,
    val featuredAlbums: String,
    val genrePlaylists: String,
    val deezerStations: String,
    val moodAndThemeMixes: String,
    val qobuzEditorialStations: String,
    val curatedMixes: String,
    val recommendedForYou: String,
    val dailyDiscovery: String,
    val staffPicks: String,
    val essentialAlbums: String,
    val radioStations: String,
    val topWorldwide: String,
    val infinitePersonalizedMix: String,
    val deezerMix: String,
    val shelfYourMixes: String,
    val shelfMoodMixes: String,
    val musicVideos: String,
    val moodRelax: String,
    val moodWorkout: String,
    val moodEnergize: String,
    val moodFocus: String,
    val moodCommute: String,
    val moodParty: String,
    val moodSleep: String,
    val moodFeelGood: String,
    val moodRomance: String,
    val moodSad: String,
    val moodChill: String,
    val moodPodcasts: String,
    val featuredPlaylistsForYou: String,
    val fromTheCommunity: String,
    val singlesAndEps: String,
    val singles: String,
    val newReleasesForYou: String,
    val coversAndRemixes: String,
    val livePerformances: String,
    val featuredOn: String,
    val latestRelease: String,
    val albumsAndSingles: String,
    val similarToPrefix: (String) -> String,
    val moreFromPrefix: (String) -> String,
    val becauseYouListenedToPrefix: (String) -> String,
    val recentlyPlayedSubtitle: String,
    val personalizedShelvesCount: (Int) -> String,
    val searchingQueryStatus: (String) -> String,
    val noSearchResults: String,
    val searchResultsHeader: (String) -> String,
    val songsFoundCount: (Int) -> String,
    val songsFoundYtmJioCount: (Int) -> String,
    val songsFoundJioCount: (Int) -> String,
    val searchErrorStatus: (String) -> String,
    val homeErrorStatus: (String) -> String,
    val artistErrorStatus: (String) -> String,
    val collectionErrorStatus: (String) -> String,
    val personalizedStationEyebrow: String,
    val sonataListenerPlaceholder: String,
    val yourListeningExperienceEyebrow: String,
    val memberSinceEyebrow: String,
)

data class PlayerStrings(
    val audioPipeline: String,
    val audioPipelineSubtitle: String,
    val autoplay: String,
    val autoplayOn: String,
    val autoplayOff: String,
    val repeatOff: String,
    val repeatAll: String,
    val repeatOne: String,
    val loadingYoutubeMusic: String,
    val startingRadio: String,
    val radioUnavailable: String,
    val startingPersonalMix: String,
    val startingDiscoveryMix: String,
    val sleepTimerPaused: String,
    val resolving: String,
    val offlineLabel: String,
    val liveStream: String,
    val noTrackPlaying: String,
    val playingTrackStatus: (String) -> String,
    val playingTrackOfflineStatus: (String) -> String,
    val resolvingTrackStatus: (String) -> String,
    val addedToPlayNextStatus: (Int) -> String,
    val addedToQueueStatus: (Int) -> String,
    val playingNextStatus: (String) -> String,
    val addedTrackToQueueStatus: (String) -> String,
    val mediaCacheClearedStatus: String,
    val imageCacheClearedStatus: String,
    val updateCheckFailed: String,
    val offlinePlaybackError: (String) -> String,
    val lyrics: String,
    val queue: String,
    val upNext: String,
    val loadingLyrics: String,
    val noLyricsAvailable: String,
    val favorite: String,
    val options: String,
    val previous: String,
    val next: String,
    val tracksCount: (Int) -> String,
    val savedCount: (Int) -> String,
    val wordSynced: String,
    val syncedLabel: String,
    val unavailableLabel: String,
    val lyricsTiming: String,
    val syncLyrics: String,
    val translateLyrics: String,
    val romanizeLyrics: String,
    val sourceLabel: (String) -> String,
    val playNext: String,
    val addToQueue: String,
    val addToPlaylist: String,
    val removeFromPlaylist: String,
    val startRadio: String,
    val goToArtist: String,
    val songInfo: String,
    val like: String,
    val unlike: String,
    val dislike: String,
    val undislike: String,
    val dislikedTrackStatus: (String) -> String,
    val removedDislikeTrackStatus: (String) -> String,
    val downloadNotifChannelName: String,
    val downloadNotifTitle: (Int) -> String,
    val downloadNotifProgress: (Int, Int, Int) -> String,
    val downloadNotifCompleteTitle: String,
    val downloadNotifCompleteBody: (Int) -> String,
    val downloadNotifWaitingWifi: String,
    val downloadNotifWaitingNetwork: String,
    val playCollection: String,
    val shufflePlay: String,
    val openAlbum: String,
    val openPlaylist: String,
    val sleepTimer: String,
    val sleepOff: String,
    val sleepEndOfTrack: String,
    val sleepMinutesRemaining: (Int) -> String,
    val audioControls: String,
    val playbackSpeed: String,
    val skipSilence: String,
    val shareCardTitle: String,
    val copyLink: String,
    val shareMore: String,
    val audioPipelineCodec: String,
    val audioPipelineBitrate: String,
    val audioPipelineSampleRate: String,
    val audioPipelineOutput: String,
    val audioPipelineSource: String,
    val audioPipelineBitTransparent: String,
    val wifiOnlyDownloadBlocked: String,
    val alreadyDownloadedNamed: (String) -> String,
    val alreadyDownloadedShort: String,
    val downloadingNamed: (String) -> String,
    val downloadFailedStreamUnavailable: String,
    val extensionVerificationTitle: String,
    val extensionOpenBrowser: String,
    val extensionUseInApp: String,
    val extensionVerificationDescription: String,
    val extensionGrantPlaceholder: String,
    val extensionApplyGrant: String,
    val extensionSessionVerified: String,
    val extensionVerificationFailed: String,
    val extensionVerifyAction: String,
    val extensionVerifyBannerSubtitle: String,

    val downloadFailedShort: String,
    val downloadFailedNamed: (String) -> String,
    val downloadedNamed: (String) -> String,
    val allTracksAlreadyDownloaded: (Int) -> String,
    val allTracksAlreadyDownloadedShort: String,
    val downloadingTracksCount: (Int) -> String,
    val downloadsClearedStatus: String,
    val removedFromCacheStatus: String,
    val signingInYtmStatus: String,
    val signedInAsStatus: (String) -> String,
    val signedInYtmStatus: String,
    val ytmSessionMissing: String,
    val ytmConfirmLogin: String,
    val ytmSaveFailed: String,
    val ytmSignOutFailed: String,
    val signedOutStatus: String,
    val engineInitErrorStatus: (String) -> String,
    val recoveringStreamStatus: String,
    val playbackStoppedStatus: (String) -> String,
    val playbackErrorStatus: (String) -> String,
    val playFailedStatus: (String) -> String,
    val streamBadgeError: String,
    val updateOpeningInstaller: String,
    val updatePermissionRequired: String,
    val updateNoApkAsset: String,
    val updateStartingDownload: String,
    val updateInstallingVersion: (String) -> String,
    val updateApkMissingRetry: String,
    val musicMode: String,
    val videoMode: String,
    val videoQualityWarningTitle: String,
    val videoQualityWarningBody: String,
    val doNotShowAgain: String,
    val switchToVideo: String,
    val videoQuality: String,
    val videoQualityAuto: String,
    val fullscreen: String,
    val exitFullscreen: String,
    val loadingVideo: String,
    val videoUnavailableStatus: String,
    val upgradingQuality: String,
    val losslessLabel: String,
    val cachedLabel: String,
    val pipelineSourceOfflineDownload: String,
    val pipelineSourceLocalMusic: String,
    val pipelineSourceAudioStream: String,
    val pipelineSourceIdle: String,
    val pipelineDspActive: String,
    val pipelineEqualizer: String,
    val pipelineLoudnessNorm: String,
    val pipelineNormOff: String,
    val pipelineNormReplayGainTrack: String,
    val pipelineNormReplayGainAlbum: String,
    val pipelineNormDynamic: String,
    val jioSaavnStreamUnavailable: String,
    val downloadStageStarting: String,
    val downloadStageDownloading: String,
    val downloadStageDownloadingVideo: String,
    val downloadStageSaving: String,
    val mixingLabel: String,
    val mixingLoopBars: (Int) -> String,
    val mixingBpmGlide: (Int, Int) -> String,
    val mixingBeatSync: String,
)

data class AiModelsStrings(
    val aiModelsHeader: String,
    val aiModelsFooter: String,
    val aiModelsStatusVerified: String,
    val aiModelsStatusInstalled: String,
    val aiModelsStatusNotInstalled: String,
    val aiModelsRevisionPrefix: String,
    val aiModelsDownload: String,
    val aiModelsCheckUpdates: String,
    val aiModelsChecking: String,
    val aiModelsAutoUpdateTitle: String,
    val aiModelsAutoUpdateDesc: String,
    val aiModelsAnalyzedCount: (Long) -> String,
    val aiModelsDiscoveryCount: (Long) -> String,
    val aiModelsClapTitle: String,
    val aiModelsClapDesc: String,
    val aiModelsClapBadge: String,
    val aiModelsBeatThisTitle: String,
    val aiModelsBeatThisDesc: String,
    val aiModelsBeatThisBadge: String,
    val aiModelsSileroTitle: String,
    val aiModelsSileroDesc: String,
    val aiModelsSileroBadge: String,
    val mixingBeatThisBadge: String,
)

data class SettingsStrings(
    val settingsTitle: String,
    val settingsSubtitle: String,
    val searchSettingsPlaceholder: String,
    val searchNoMatch: (String) -> String,
    val sectionAudioQuality: String,
    val sectionTheme: String,
    val sectionLanguage: String,
    val sectionGlassMotion: String,
    val sectionPlayerCovers: String,
    val catPlayback: String,
    val streamingQuality: String,
    val downloadQuality: String,
    val designTheme: String,
    val colorAppearance: String,
    val appLanguage: String,
    val appLanguageDesc: String,
    val langSystem: String,
    val langEnglish: String,
    val langTurkish: String,
    val langRussian: String,
    val langSystemDesc: String,
    val langEnglishDesc: String,
    val langTurkishDesc: String,
    val langRussianDesc: String,
    val themeModeSystem: String,
    val themeModeLight: String,
    val themeModeDark: String,
    val liquidGlass: String,
    val liquidGlassDesc: String,
    val liquidGlassApiHint: String,
    val glassPerformanceMode: String,
    val glassPerformanceDesc: String,
    val reduceDynamicBlur: String,
    val reduceDynamicBlurDesc: String,
    val reduceAnimation: String,
    val reduceAnimationDesc: String,
    val fullScreenCoverArt: String,
    val fullScreenCoverArtDesc: String,
    val animatedArtwork: String,
    val animatedArtworkDesc: String,
    val animatedArtworkCellular: String,
    val animatedArtworkCellularDesc: String,
    val artworkTintedPages: String,
    val fullScreenDetailCover: String,
    val fullScreenDetailCoverDesc: String,
    val showTotalDuration: String,
    val showTotalDurationDesc: String,
    val playerBackdrop: String,
    val hdrQualitySources: String,
    val footerQualitySources: String,
    val includeJioSaavnDownloads: String,
    val includeJioSaavnDownloadsDesc: String,
    val includeExtensionsDownloads: String,
    val includeExtensionsDownloadsDesc: String,
    val autoDownloadPlayedFlac: String,
    val autoDownloadPlayedFlacDesc: String,
    val autoUpgradeDownloadsToFlac: String,
    val autoUpgradeDownloadsToFlacDesc: String,
    val hdrStreamingAccounts: String,
    val providerActiveTag: String,
    val providerUseAction: String,
    val hdrAnonymousUsageStats: String,
    val anonymousUsageStatsTitle: String,
    val anonymousUsageStatsDesc: String,
    val anonymousUsageStatsFooter: String,
    val wifiOnlyDownloads: String,
    val wifiOnlyDownloadsDesc: String,
    val autoDownloadLiked: String,
    val autoDownloadLikedDesc: String,
    val updateDownloadsFlac: String,
    val updateDownloadsFlacDesc: String,
    val updateDownloadsScanning: (Int) -> String,
    val updateDownloadsProgress: (Int, Int, Int) -> String,
    val updateDownloadsUpgraded: (Int) -> String,
    val updateDownloadsNoFlacFound: (Int) -> String,
    val updateDownloadsAlreadyFlac: String,
    val hdrVideoDownloads: String,
    val footerVideoDownloads: String,
    val downloadVideosIfAvailable: String,
    val downloadVideosIfAvailableDesc: String,
    val videoDownloadQuality: String,
    val videoDl1080Title: String,
    val videoDl1080Desc: String,
    val videoDl1080Size: String,
    val videoDl720Title: String,
    val videoDl720Desc: String,
    val videoDl720Size: String,
    val videoDl480Title: String,
    val videoDl480Desc: String,
    val videoDl480Size: String,
    val videoDl360Title: String,
    val videoDl360Desc: String,
    val videoDl360Size: String,
    val downloadingVideoStatus: String,
    val hdrStorageLocation: String,
    val footerStorageLocation: String,
    val downloadLocation: String,
    val storageLocationInternal: String,
    val storageLocationExternal: String,
    val storageInternalDesc: String,
    val storageExternalDesc: String,
    val storageInternalLabel: String,
    val storageExternalLabel: String,
    val downloadedStorage: String,
    val removeAllDownloadsConfirmTitle: String,
    val removeAllDownloadsConfirmBody: (Int, String) -> String,
    val deleteAllOfflineSongs: (Int) -> String,
    val hdrQueueTransitions: String,
    val autoplayDesc: String,
    val crossfade: String,
    val automixTitle: String,
    val automixDesc: String,
    val aiModels: AiModelsStrings,
    val skipSilenceDesc: String,
    val sleepTimerFadeOut: String,
    val sleepTimerFadeOutDesc: String,
    val hdrSpeedAndTiming: String,
    val hdrHomeFeed: String,
    val footerHomeFeed: String,
    val hideRecents: String,
    val hideRecentsDesc: String,
    val hideTopPicks: String,
    val hideTopPicksDesc: String,
    val hideHomeMoods: String,
    val hideHomeMoodsDesc: String,
    val hideHomeVideos: String,
    val hideHomeVideosDesc: String,
    val squareVideoThumbnails: String,
    val squareVideoThumbnailsDesc: String,
    val hideLyricsPreview: String,
    val hideLyricsPreviewDesc: String,
    val blurUnfocusedLyrics: String,
    val blurUnfocusedLyricsDesc: String,
    val wordByWordSync: String,
    val wordByWordSyncDesc: String,
    val translateLyricsDesc: String,
    val translationLanguage: String,
    val romanizeLyricsDesc: String,
    val globalLyricOffset: String,
    val footerAppearanceTheme: String,
    val hdrDisplayRendering: String,
    val footerDisplayRendering: String,
    val refreshRateHigh: String,
    val refreshRateDesc: String,
    val hdrStorageCache: String,
    val downloadedSongs: String,
    val clearAudioCache: String,
    val clearAudioCacheDesc: String,
    val pageCacheLabel: String,
    val cacheLimitLabel: String,
    val cacheBreakdownAudio: String,
    val cacheBreakdownArtwork: String,
    val cacheBreakdownCanvas: String,
    val cacheBreakdownTotal: String,
    val editLocalMetadata: String,
    val metadataTitle: String,
    val metadataArtist: String,
    val metadataAlbum: String,
    val metadataAlbumArtist: String,
    val metadataYear: String,
    val metadataGenre: String,
    val metadataTrackNumber: String,
    val metadataComment: String,
    val metadataChooseCover: String,
    val metadataRemoveCover: String,
    val metadataSaveSuccess: String,
    val metadataSaveFailed: String,
    val metadataReadFailed: String,
    val clearImageCache: String,
    val clearImageCacheDesc: String,
    val hdrPlayerSystem: String,
    val hideStatusBarPlayer: String,
    val hideStatusBarPlayerDesc: String,
    val hideQualityBadge: String,
    val hideQualityBadgeDesc: String,
    val stopMusicOnClose: String,
    val stopMusicOnCloseDesc: String,
    val showNerdStats: String,
    val showNerdStatsDesc: String,
    val hdrYtmAccount: String,
    val connectedStatus: String,
    val ytmSessionActive: String,
    val signInYtmSettingsSubtitle: String,
    val signOutDesc: String,
    val signInYtmTitle: String,
    val signInYtmDesc: String,
    val hdrAboutUpdates: String,
    val sonataVersion: String,
    val downloadUpdateVersion: (String) -> String,
    val openReleaseApk: String,
    val checkForUpdates: String,
    val checkingForUpdates: String,
    val compareGithubReleases: String,
    val footerStreamingQuality: String,
    val hdrOrderedHighestToSmallest: String,
    val footerDownloadQuality: String,
    val qualityLossless: String,
    val qualityHigh: String,
    val qualityMedium: String,
    val qualityLow: String,
    val qualityLosslessDetail: String,
    val qualityHighDetail: String,
    val qualityMediumDetail: String,
    val qualityLowDetail: String,
    val qualityLosslessDesc: String,
    val qualityHighDesc: String,
    val qualityMediumDesc: String,
    val qualityLowDesc: String,
    val dlHighest: String,
    val dlHigh: String,
    val dlStandard: String,
    val dlLow: String,
    val themeBasicDesc: String,
    val backdropMesh: String,
    val backdropWaves: String,
    val backdropBlurred: String,
    val backdropMeshDesc: String,
    val backdropWavesDesc: String,
    val backdropBlurredDesc: String,
    val loudnessNormalization: String,
    val loudnessNormalizationDesc: String,
    val normModeOff: String,
    val normModeOffDesc: String,
    val normModeReplayGainTrack: String,
    val normModeReplayGainTrackDesc: String,
    val normModeReplayGainAlbum: String,
    val normModeReplayGainAlbumDesc: String,
    val normModeDynamic: String,
    val normModeDynamicDesc: String,
    val equalizerTitle: String,
    val eqPresetFlat: String,
    val eqPresetHarman: String,
    val eqPresetBassBoost: String,
    val eqPresetDeepSub: String,
    val eqPresetVocal: String,
    val eqPresetAcoustic: String,
    val eqPresetElectronic: String,
    val eqPresetRock: String,
    val eqPresetClassical: String,
    val eqPresetLateNight: String,
    val eqPresetTrebleSparkle: String,
    val eqPresetPodcast: String,
    val eqPresetCustom: String,
    val storageFreeOf: (String, String) -> String,
) {
    val aiModelsHeader: String get() = aiModels.aiModelsHeader
    val aiModelsFooter: String get() = aiModels.aiModelsFooter
    val aiModelsStatusVerified: String get() = aiModels.aiModelsStatusVerified
    val aiModelsStatusInstalled: String get() = aiModels.aiModelsStatusInstalled
    val aiModelsStatusNotInstalled: String get() = aiModels.aiModelsStatusNotInstalled
    val aiModelsRevisionPrefix: String get() = aiModels.aiModelsRevisionPrefix
    val aiModelsDownload: String get() = aiModels.aiModelsDownload
    val aiModelsCheckUpdates: String get() = aiModels.aiModelsCheckUpdates
    val aiModelsChecking: String get() = aiModels.aiModelsChecking
    val aiModelsAutoUpdateTitle: String get() = aiModels.aiModelsAutoUpdateTitle
    val aiModelsAutoUpdateDesc: String get() = aiModels.aiModelsAutoUpdateDesc
    val aiModelsAnalyzedCount: (Long) -> String get() = aiModels.aiModelsAnalyzedCount
    val aiModelsDiscoveryCount: (Long) -> String get() = aiModels.aiModelsDiscoveryCount
    val aiModelsClapTitle: String get() = aiModels.aiModelsClapTitle
    val aiModelsClapDesc: String get() = aiModels.aiModelsClapDesc
    val aiModelsClapBadge: String get() = aiModels.aiModelsClapBadge
    val aiModelsBeatThisTitle: String get() = aiModels.aiModelsBeatThisTitle
    val aiModelsBeatThisDesc: String get() = aiModels.aiModelsBeatThisDesc
    val aiModelsBeatThisBadge: String get() = aiModels.aiModelsBeatThisBadge
    val aiModelsSileroTitle: String get() = aiModels.aiModelsSileroTitle
    val aiModelsSileroDesc: String get() = aiModels.aiModelsSileroDesc
    val aiModelsSileroBadge: String get() = aiModels.aiModelsSileroBadge
    val mixingBeatThisBadge: String get() = aiModels.mixingBeatThisBadge
}

data class EqStrings(
    val eqCustomPresets: String,
    val eqSavePreset: String,
    val eqSavePresetTitle: String,
    val eqPresetNamePlaceholder: String,
    val eqPresetNameHint: String,
    val eqPresetNameReservedError: String,
    val eqPresetNameTooLongError: String,
    val eqDeletePreset: String,
    val eqAutoPerDevice: String,
    val eqAutoPerDeviceDesc: String,
    val eqActiveOutputDevice: String,
    val eqDeviceBindingAction: String,
    val eqDeviceNoPreset: String,
    val eqSavedDeviceBindings: String,
    val eqUnbindDevice: String,
    val eqDeviceKindBluetooth: String,
    val eqDeviceKindUsb: String,
    val eqDeviceKindWired: String,
    val eqDeviceKindSpeaker: String,
    val eqDeviceKindOther: String,
    val eqDeviceLabelBluetoothAudio: String,
    val eqDeviceLabelUsbAudio: String,
    val eqDeviceLabelWiredHeadphones: String,
    val eqStudioTitle: String,
    val eqOpenStudio: String,
    val eqTabGraphic: String,
    val eqTabParametric: String,
    val eqTabToneStage: String,
    val eqBypassAb: String,
    val eqBypassed: String,
    val eqActive: String,
    val eqPreamp: String,
    val eqAutoHeadroom: String,
    val eqSoftLimiter: String,
    val eqReset: String,
    val eqImportAutoEq: String,
    val eqImportAutoEqSuccess: String,
    val eqImportAutoEqError: String,
    val eqFilterType: String,
    val eqFilterPeaking: String,
    val eqFilterLowShelf: String,
    val eqFilterHighShelf: String,
    val eqFilterLowPass: String,
    val eqFilterHighPass: String,
    val eqFrequency: String,
    val eqGain: String,
    val eqQualityQ: String,
    val eqBandEnabled: String,
    val eqBassTone: String,
    val eqTrebleTone: String,
    val eqStereoBalance: String,
    val eqStereoWidth: String,
    val eqHeadphoneCrossfeed: String,
    val eqBalanceLeft: String,
    val eqBalanceCenter: String,
    val eqBalanceRight: String,
)

data class SmartSyncStrings(
    val hdrSmartOfflineSync: String,
    val footerSmartOfflineSync: String,
    val smartOfflineSync: String,
    val smartOfflineSyncDesc: String,
    val smartSyncPinnedPlaylists: String,
    val smartSyncPinnedPlaylistsDesc: String,
    val smartSyncLikedSongs: String,
    val smartSyncLikedSongsDesc: String,
    val smartSyncWifiOnly: String,
    val smartSyncWifiOnlyDesc: String,
    val smartSyncPersonalMixes: String,
    val smartSyncPersonalMixesDesc: String,
    val smartSyncRequireCharging: String,
    val smartSyncRequireChargingDesc: String,
    val backgroundChargingAnalysis: String,
    val backgroundChargingAnalysisDesc: String,
    val smartSyncStorageLimit: String,
    val smartSyncIntervalLabel: String,
    val smartSyncIntervalHoursChip: (Int) -> String,
    val smartSyncStorageUsage: (String, Int) -> String,
    val smartSyncNow: String,
    val smartSyncCancel: String,
    val smartSyncRunning: (Int, Int) -> String,
    val smartSyncUpToDate: String,
    val smartSyncPausedWifi: String,
    val smartSyncLimitReached: (Int) -> String,
    val smartSyncNoSources: String,
    val smartSyncFailed: String,
    val smartSyncCompleted: (Int) -> String,
)

data class DiscordStrings(
    val catDiscord: String,
    val discordSummary: String,
    val hdrDiscordAccount: String,
    val hdrDiscordPresence: String,
    val discordSignInTitle: String,
    val discordSignInSubtitle: String,
    val discordSignInCompleting: String,
    val discordSignInVerifying: String,
    val discordSignInVerifyFailed: String,
    val discordTokenTab: String,
    val discordWebTab: String,
    val discordManualTokenTitle: String,
    val discordManualTokenHint: String,
    val discordManualTokenLabel: String,
    val discordManualTokenInvalid: String,
    val discordSignInAction: String,
    val discordSignInActionDesc: String,
    val discordSignOutAction: String,
    val discordSignOutDesc: String,
    val discordConsentTitle: String,
    val discordConsentBody: String,
    val discordConsentContinue: String,
    val discordEnableRpc: String,
    val discordEnableRpcDesc: String,
    val discordActivityType: String,
    val discordActivityListening: String,
    val discordActivityPlaying: String,
    val discordActivityWatching: String,
    val discordActivityCompeting: String,
    val discordShowTimestamps: String,
    val discordShowTimestampsDesc: String,
    val discordShowArtwork: String,
    val discordShowArtworkDesc: String,
    val discordShowButtons: String,
    val discordShowButtonsDesc: String,
    val discordSimpleSummaryTitle: String,
    val discordSimpleSummaryDesc: String,
    val discordStatusLabel: String,
    val discordStatusConnected: String,
    val discordStatusConnectedAs: (String) -> String,
    val discordStatusConnecting: String,
    val discordStatusReconnecting: String,
    val discordStatusDisconnected: String,
    val discordStatusAuthFailed: String,
    val discordStatusConnectionFailed: String,
    val discordStatusError: (String) -> String,
    val discordReconnect: String,
    val discordWebViewRendererGoneTitle: String,
    val discordWebViewRendererGoneBody: String,
    val discordWebViewUnavailableTitle: String,
    val discordWebViewUnavailableBody: String,
    val discordWebViewLoadErrorTitle: String,
    val discordWebViewLoadErrorBody: String,
)

data class ThemeOverhaulStrings(
    val themeBasicName: String,
    val themeCrimsonShort: String,
    val themeCrimsonDesc: String,
    val themeMaterial3Short: String,
    val themeMaterial3Desc: String,
    val materialDynamicColor: String,
    val materialDynamicColorDesc: String,
    val greetingMorning: String,
    val greetingAfternoon: String,
    val greetingEvening: String,
    val exploreSegmentExplore: String,
    val exploreSegmentRadio: String,
    val featuredLabel: String,
)

data class LyricShareStrings(
    val shareLyricsTitle: String,
    val shareLyricsSubtitle: String,
    val selectLinesHint: (Int) -> String,
    val selectedLinesCount: (Int, Int) -> String,
    val maxLinesLimitReached: (Int) -> String,
    val formatVideo: String,
    val formatImage: String,
    val styleGradient: String,
    val styleAmbient: String,
    val styleClassic: String,
    val switchToCard: String,
    val switchToStory: String,
    val showSonataLogo: String,
    val savedVideoToGallery: String,
    val failedToSaveVideo: String,
    val renderingVideo: String,
    val shareLyricsAction: String,
)

data class AudioOutputStrings(
    val title: String,
    val usersPhone: (String) -> String,
    val thisPhoneFallback: String,
    val playingHere: String,
    val tapToPlayHere: String,
    val castingTo: (String) -> String,
    val castDevicesTitle: String,
    val castScanning: String,
    val castNoDevices: String,
    val castDisconnect: String,
    val volumeLabel: String,
    val pcmSummary: (Int, String) -> String,
    val pipelineSignalPathSubtitle: String,
    val stageTrackInfo: String,
    val stageDecoder: String,
    val stageResampler: String,
    val stageDsp: String,
    val fieldFormat: String,
    val fieldBitDepth: String,
    val fieldPcmDataRate: String,
    val fieldChannels: String,
    val fieldDecoderName: String,
    val fieldOutputFormat: String,
    val fieldIoRate: String,
    val fieldType: String,
    val fieldCutoffFrequency: String,
    val fieldQuality: String,
    val resamplerNative: String,
    val resamplerActive: String,
    val qualityBitExact: String,
    val qualityHighPrecision: String,
    val dspActiveEffects: String,
    val dspPlaybackSpeed: (String) -> String,
    val fieldTransport: String,
    val fieldOutputCodecHw: String,
    val usbBitPerfectTitle: String = "USB DAC Bit-Perfect",
    val usbBitPerfectDesc: String = "Bypass Android 14+ mixer for bit-exact USB DAC output and auto-bypass software DSP",
    val bitPerfectActiveLabel: String = "Bit-Perfect Active",
    val bitPerfectRateMatchedLabel: String = "Rate Matched (Shared)",
    val bitPerfectUnsupportedLabel: String = "Shared Mixer (Android 14+ USB DAC required)",
    val bitPerfectAutoBypassNote: String = "DSP auto-bypassed while USB Bit-Perfect is active",
    val transportBluetoothA2dp: String = "Bluetooth A2DP",
    val transportBluetoothLeAudio: String = "Bluetooth LE Audio (LC3)",
    val transportBluetoothAsha: String = "Bluetooth ASHA",
    val transportUsbDac: String = "USB Audio / DAC",
    val transportWired35mm: String = "Wired 3.5mm",
    val transportLineAnalog: String = "Line Out (Analog)",
    val transportLineDigital: String = "Line Out (Digital)",
    val transportHdmi: String = "HDMI",
    val transportSpeaker: String = "Speaker",
    val transportFallback: String = "Audio Output",
    val codecA2dpSystem: String = "A2DP (System BT Codec)",
    val stageSourceQuality: String = "Source & Quality",
    val stageDecoderOutput: String = "Decoder & Output",
    val stageMixerDsp: String = "Mixer & DSP",
    val pipelineTechnicalDetails: String = "Technical Details",
    val pipelineMixerCapability: String = "Mixer Capability",
    val pipelineDspStatus: String = "DSP Status",
    val pipelineDspBypassedBitPerfect: String = "Bypassed (Bit-Perfect)",
    val pipelineDspClean: String = "Off (Bit-Transparent)",
    val pipelineDspBandsCount: (Int) -> String = { count -> if (count == 1) "1 band" else "$count bands" },
    val pipelineMixerNoUsb: String = "Shared mixer (no USB DAC)",
    val pipelineMixerHalLimit: String = "Bit-Perfect unsupported (HAL limit)",
    val pipelineMixerBitPerfectReady: String = "UAC 2.0 Bit-Perfect ready",
)

data class OnboardingStrings(
    val welcomeTitle: String,
    val welcomeSubtitle: String,
    val displayNamePrompt: String,
    val displayNamePlaceholder: String,
    val displayNameHelper: String,
    val nextButton: String,
    val connectYouTubeTitle: String,
    val connectYouTubeSubtitle: String,
    val signInWithGoogle: String,
    val skipSignIn: String,
    val localModeTitle: String = "Local Mode",
    val localModeSubtitle: String = "Play device files & self-hosted servers without any streaming account",
    val orSignInWithService: String = "Or sign in with a streaming service",
    val streamingServicesTitle: String = "Choose how you listen",
    val streamingServicesSubtitle: String = "Go 100% local or connect YouTube Music, Tidal, or Qobuz. Each service stays completely isolated.",
    val displayNameSettingTitle: String,
    val displayNameSettingDesc: String,
    val showWelcomeScreen: String,
    val showWelcomeScreenDesc: String,
)

data class FontPickerStrings(
    val title: String,
    val subtitle: String,
    val searchPlaceholder: String,
    val importFontButton: String,
    val systemDefaultTitle: String,
    val systemDefaultSubtitle: String,
    val sonataSansTitle: String,
    val sonataSansSubtitle: String,
    val sectionInstalled: String,
    val sectionCurated: String,
    val searchOnlineAction: (String) -> String,
    val downloading: String,
    val downloaded: String,
    val imported: String,
    val selected: String,
    val deleteFont: String,
    val downloadFontFailed: String,
    val importFontFailed: String,
    val fontImportedToast: (String) -> String,
    val fontDownloadedToast: (String) -> String,
    val sampleLyricLine1: String,
    val sampleLyricLine2: String,
    val noMatchingFonts: String,
    val categoryAll: String,
    val categorySans: String,
    val categorySerif: String,
    val categoryMono: String,
    val categoryCustom: String,
    val categoryDisplay: String = "Display",
    val styleHints: Map<String, String> = emptyMap(),
) {
    fun styleHintFor(fontId: String, fallback: String): String = styleHints[fontId] ?: fallback
}

data class OverhaulExtraStrings(
    val sortMenuTitle: String,
    val sortDateAdded: String,
    val sortDefaultOrder: String,
    val sortTitleAsc: String,
    val sortTitleDesc: String,
    val searchInPlaylist: String,
    val lyricsSourceLink: (String) -> String,
)

data class SettingsV2Strings(
    val catAppearancePerf: String,
    val catPlaybackContent: String,
    val catDownloadsStorage: String,
    val catIntegrations: String,
    val catDataUpdates: String,
    val catWearOs: String,
    val catExtensions: String,
    val wearPairingStatusTitle: String,
    val wearPairedCount: (Int) -> String,
    val wearNotPaired: String,
    val wearDataLayerActive: (String) -> String,
    val wearFossOnlyNote: String,
    val wearSyncActionSubtitle: String,
)

data class AccountArtistsStrings(
    val followedArtistsTitle: String,
    val followedArtistsSubtitle: String,
    val followedArtistsCount: (Int) -> String,
    val followedArtistsEmptyTitle: String,
    val followedArtistsEmptySubtitle: String,
    val followedArtistsSignInHint: String,
    val unfollow: String,
    val followArtistCd: (String) -> String,
    val unfollowArtistCd: (String) -> String,
    val followedArtistStatus: (String) -> String,
    val unfollowedArtistStatus: (String) -> String,
    val artistFollowUpdateFailed: String,
    val streamingPlatformsTitle: String,
    val streamingPlatformsSubtitle: String,
    val providerStatusActive: String,
    val providerStatusSwitch: String,
    val providerStatusSignIn: String,
    val providerStatusConnected: String,
    val releasesCount: (Int) -> String,
)

data class LyricsProviderStrings(
    val lyricsProviderAction: String,
    val lyricsProviderButtonCd: String,
    val lyricsProviderSheetTitle: String,
    val lyricsProviderSheetSubtitle: String,
    val lyricsProviderLoading: String,
    val lyricsProviderFetchingMore: String,
    val lyricsSyncWordSynced: String,
    val lyricsSyncLineSynced: String,
    val lyricsSyncPlain: String,
    val lyricsSyncAuto: String,
    val lyricsProviderLineCount: (Int) -> String,
    val lyricsProviderEmpty: String,
    val lyricsProviderNoLyricsFrom: (String) -> String,
    val lyricsProviderActive: String,
    val lyricsProviderSelectedCd: String,
    val lyricsProviderPriorityHint: String,
    val lyricsProviderMoveUpCd: String,
    val lyricsProviderMoveDownCd: String,
    val lyricsProviderUnavailableShort: String,
    val lyricsProviderResetOrder: String,
)

data class ProviderAuthAndDownloadStrings(
    val extensionTokenAction: String,
    val providerAuthDeezerSubtitle: String,
    val providerAuthTidalSubtitle: String,
    val providerAuthYtmSubtitle: String,
    val providerAuthChoosePlatformTitle: String,
    val providerAuthChoosePlatformSubtitle: String,
    val providerAuthSwitchAccount: String,
    val providerAuthConnectedBadge: String,
    val providerAuthAutoDetected: String,
    val providerAuthAlreadyLoggedInHint: String,
    val providerAuthUseCurrentSession: String,
    val providerAuthResetWebSession: String,
    val providerAuthArlCookie: String,
    val providerAuthWebSignIn: String,
    val providerAuthArlToken: String,
    val providerAuthDeezerArlHint: String,
    val providerAuthDeezerArlLabel: String,
    val providerAuthQobuzSubtitle: String,
    val providerAuthWebSso: String,
    val providerAuthEmailPassword: String,
    val providerAuthEmailOrUsername: String,
    val providerAuthPassword: String,
    val providerAuthQobuzTokenLabel: String,
    val providerAuthDeviceCode: String,
    val providerAuthOpenTidalLink: String,
    val providerAuthWaitingConfirmation: String,
    val providerAuthStartFailed: (String) -> String,
    val providerAuthFailed: (String) -> String,
    val providerAuthDeviceStartFailed: (String) -> String,
    val providerAuthTokenFailed: (String) -> String,
    val dlLosslessFlac: String,
    val dlLosslessFlacDesc: String,
    val dlLosslessFlacSize: String,
    val dlHighestDesc: String,
    val dlHighestSize: String,
    val dlHighDesc: String,
    val dlHighSize: String,
    val dlStandardDesc: String,
    val dlStandardSize: String,
    val dlLowDesc: String,
    val dlLowSize: String,
    val moodFeelingBlue: String,
    val moodHeartbreak: String,
)

private fun ruPlural(count: Int, one: String, few: String, many: String): String {
    val abs = kotlin.math.abs(count)
    val mod100 = abs % 100
    val mod10 = abs % 10
    val word = when {
        mod100 in 11..14 -> many
        mod10 == 1 -> one
        mod10 in 2..4 -> few
        else -> many
    }
    return "$count $word"
}

private val EnglishThemeOverhaulStrings = ThemeOverhaulStrings(
    themeBasicName = "Basic",
    themeCrimsonShort = "Crimson",
    themeCrimsonDesc = "Gothic velvet, filigree & serif",
    themeMaterial3Short = "Material 3",
    themeMaterial3Desc = "Expressive Android & Material You",
    materialDynamicColor = "Material You Dynamic Color",
    materialDynamicColorDesc = "Adapt surfaces and accents to your wallpaper palette",
    greetingMorning = "Good morning",
    greetingAfternoon = "Good afternoon",
    greetingEvening = "Good evening",
    exploreSegmentExplore = "Explore",
    exploreSegmentRadio = "Mix",
    featuredLabel = "FEATURED",
)

private val EnglishLyricShareStrings = LyricShareStrings(
    shareLyricsTitle = "Share lyrics",
    shareLyricsSubtitle = "Your selected lines are placed on a card with the cover art.",
    selectLinesHint = { n -> "Select up to $n lines" },
    selectedLinesCount = { c, m -> "$c/$m selected" },
    maxLinesLimitReached = { n -> "You can select up to $n lines" },
    formatVideo = "Video",
    formatImage = "Image",
    styleGradient = "Gradient",
    styleAmbient = "Ambient",
    styleClassic = "Classic",
    switchToCard = "Switch to Card",
    switchToStory = "Switch to Story",
    showSonataLogo = "Show Sonata logo",
    savedVideoToGallery = "Saved video to Movies/Sonata",
    failedToSaveVideo = "Failed to save video",
    renderingVideo = "Rendering video…",
    shareLyricsAction = "Share lyrics",
)

private val EnglishAudioOutputStrings = AudioOutputStrings(
    title = "Audio output",
    usersPhone = { name -> "$name’s Phone" },
    thisPhoneFallback = "This Phone",
    playingHere = "Playing here",
    tapToPlayHere = "Tap to play on this device",
    castingTo = { name -> "Casting to $name" },
    castDevicesTitle = "Cast Devices",
    castScanning = "Searching for Cast devices...",
    castNoDevices = "No Cast receivers found nearby",
    castDisconnect = "Stop casting",
    volumeLabel = "Volume",
    pcmSummary = { bits, rate -> "$bits-bit PCM • $rate" },
    pipelineSignalPathSubtitle = "Live signal path from decoder to output",
    stageTrackInfo = "Track Info",
    stageDecoder = "Decoder",
    stageResampler = "Resampler",
    stageDsp = "DSP",
    fieldFormat = "Format",
    fieldBitDepth = "Bit Depth",
    fieldPcmDataRate = "PCM Data Rate",
    fieldChannels = "Channels",
    fieldDecoderName = "Decoder Name",
    fieldOutputFormat = "Output Format",
    fieldIoRate = "I/O Rate",
    fieldType = "Type",
    fieldCutoffFrequency = "Cutoff Frequency",
    fieldQuality = "Quality",
    resamplerNative = "Native (1:1 Bypass)",
    resamplerActive = "AudioFlinger Sinc",
    qualityBitExact = "Bit-Exact",
    qualityHighPrecision = "32-bit Float / High",
    dspActiveEffects = "Active Effects",
    dspPlaybackSpeed = { speed -> "Playback Speed ($speed)" },
    fieldTransport = "Transport",
    fieldOutputCodecHw = "Output Codec / HW",
    usbBitPerfectTitle = "USB DAC Bit-Perfect (Android 14+)",
    usbBitPerfectDesc = "Bypass Android mixer for native PCM USB DAC output and auto-bypass software DSP",
    bitPerfectActiveLabel = "Bit-Perfect Active",
    bitPerfectRateMatchedLabel = "Rate Matched (Shared)",
    bitPerfectUnsupportedLabel = "Shared Mixer (Android 14+ USB DAC required)",
    bitPerfectAutoBypassNote = "EQ, normalization, speed, and skip-silence auto-bypassed in Bit-Perfect mode",
    transportBluetoothA2dp = "Bluetooth A2DP",
    transportBluetoothLeAudio = "Bluetooth LE Audio (LC3)",
    transportBluetoothAsha = "Bluetooth ASHA",
    transportUsbDac = "USB Audio / DAC",
    transportWired35mm = "Wired 3.5mm",
    transportLineAnalog = "Line Out (Analog)",
    transportLineDigital = "Line Out (Digital)",
    transportHdmi = "HDMI",
    transportSpeaker = "Speaker",
    transportFallback = "Audio Output",
    codecA2dpSystem = "A2DP (System BT Codec)",
    stageSourceQuality = "Source & Quality",
    stageDecoderOutput = "Decoder & Output",
    stageMixerDsp = "Mixer & DSP",
    pipelineTechnicalDetails = "Technical Details",
    pipelineMixerCapability = "Mixer Capability",
    pipelineDspStatus = "DSP Status",
    pipelineDspBypassedBitPerfect = "Bypassed (Bit-Perfect)",
    pipelineDspClean = "Off (Bit-Transparent)",
    pipelineDspBandsCount = { count -> if (count == 1) "1 band" else "$count bands" },
    pipelineMixerNoUsb = "Shared mixer (no USB DAC)",
    pipelineMixerHalLimit = "Bit-Perfect unsupported (HAL limit)",
    pipelineMixerBitPerfectReady = "UAC 2.0 Bit-Perfect ready",
)

private val EnglishOnboardingStrings = OnboardingStrings(
    welcomeTitle = "Welcome to Sonata",
    welcomeSubtitle = "High-fidelity music, synced lyrics, and listening together.",
    displayNamePrompt = "How should we call you?",
    displayNamePlaceholder = "Your name",
    displayNameHelper = "Friends see this when you use Listen Together. You can change it later in Settings.",
    nextButton = "Next",
    connectYouTubeTitle = "Connect your YouTube account",
    connectYouTubeSubtitle = "Sync your playlists, liked songs, and personalized mixes seamlessly.",
    signInWithGoogle = "Sign in with Google",
    skipSignIn = "Skip sign in",
    localModeTitle = "Local Mode",
    localModeSubtitle = "Use local files & self-hosted servers offline with zero cloud tracking",
    orSignInWithService = "Or sign in with a streaming service",
    streamingServicesTitle = "Choose your music source",
    streamingServicesSubtitle = "Start in Local Mode or connect YouTube Music, Tidal, Qobuz, or Deezer. Your feeds and history stay isolated per service.",
    displayNameSettingTitle = "Display Name",
    displayNameSettingDesc = "Shown on your device label and Listen Together sessions",
    showWelcomeScreen = "Show Welcome Screen",
    showWelcomeScreenDesc = "Replay the 2-step welcome experience",
)

private val EnglishFontPickerStrings = FontPickerStrings(
    title = "Lyrics Font",
    subtitle = "Choose a curated font, download from Google Fonts, or import your own.",
    searchPlaceholder = "Search fonts or enter Google Font name…",
    importFontButton = "Import .ttf / .otf",
    systemDefaultTitle = "System Default",
    systemDefaultSubtitle = "Device default sans-serif",
    sonataSansTitle = "Sonata Sans (Built-in)",
    sonataSansSubtitle = "Plus Jakarta Sans • Bundled",
    sectionInstalled = "Installed & Custom",
    sectionCurated = "Popular Fonts",
    searchOnlineAction = { q -> "Download \"$q\" from Google Fonts" },
    downloading = "Downloading…",
    downloaded = "Downloaded",
    imported = "Imported",
    selected = "Active",
    deleteFont = "Delete font",
    downloadFontFailed = "Could not download font",
    importFontFailed = "Invalid or unsupported font file",
    fontImportedToast = { name -> "Imported $name" },
    fontDownloadedToast = { name -> "Downloaded $name" },
    sampleLyricLine1 = "Aa Bb Cc — Synced lyric preview",
    sampleLyricLine2 = "Clean typography in every verse",
    noMatchingFonts = "No matching fonts",
    categoryAll = "All",
    categorySans = "Sans",
    categorySerif = "Serif",
    categoryMono = "Mono",
    categoryCustom = "Custom",
    categoryDisplay = "Display",
)

private val EnglishOverhaulExtraStrings = OverhaulExtraStrings(
    sortMenuTitle = "Sort by",
    sortDateAdded = "Date added",
    sortDefaultOrder = "Default order",
    sortTitleAsc = "Alphabetical A-Z",
    sortTitleDesc = "Alphabetical Z-A",
    searchInPlaylist = "Search in playlist",
    lyricsSourceLink = { src -> "Lyrics: $src" },
)

private val EnglishSettingsV2Strings = SettingsV2Strings(
    catAppearancePerf = "Appearance & Performance",
    catPlaybackContent = "Playback & Content",
    catDownloadsStorage = "Downloads & Storage",
    catIntegrations = "Integrations",
    catDataUpdates = "Data & Updates",
    catWearOs = "Wear OS",
    catExtensions = "Extensions",
    wearPairingStatusTitle = "Watch Status",
    wearPairedCount = { n -> if (n == 1) "1 paired device" else "$n paired devices" },
    wearNotPaired = "No watch paired",
    wearDataLayerActive = { names -> "Connected: $names" },
    wearFossOnlyNote = "Wear OS Data Layer sync requires the GMS flavor, or pair over local Wi-Fi when available.",
    wearSyncActionSubtitle = "Transfer your YouTube Music session and Connect pairing via 6-digit PIN",
)

private val TurkishThemeOverhaulStrings = ThemeOverhaulStrings(
    themeBasicName = "Basic",
    themeCrimsonShort = "Crimson",
    themeCrimsonDesc = "Gotik kadife, telkari ve serif",
    themeMaterial3Short = "Material 3",
    themeMaterial3Desc = "Ekspresif Android ve Material You",
    materialDynamicColor = "Material You Dinamik Renk",
    materialDynamicColorDesc = "Yüzey ve vurguları duvar kağıdı paletine uyarla",
    greetingMorning = "Günaydın",
    greetingAfternoon = "İyi günler",
    greetingEvening = "İyi akşamlar",
    exploreSegmentExplore = "Keşfet",
    exploreSegmentRadio = "Mix",
    featuredLabel = "ÖNE ÇIKAN",
)

private val RussianThemeOverhaulStrings = ThemeOverhaulStrings(
    themeBasicName = "Basic",
    themeCrimsonShort = "Crimson",
    themeCrimsonDesc = "Готический бархат, филигрань и сериф",
    themeMaterial3Short = "Material 3",
    themeMaterial3Desc = "Выразительный Android и Material You",
    materialDynamicColor = "Динамические цвета Material You",
    materialDynamicColorDesc = "Подстраивать цвета интерфейса под обои",
    greetingMorning = "Доброе утро",
    greetingAfternoon = "Добрый день",
    greetingEvening = "Добрый вечер",
    exploreSegmentExplore = "Обзор",
    exploreSegmentRadio = "Микс",
    featuredLabel = "РЕКОМЕНДУЕМ",
)

private val TurkishLyricShareStrings = LyricShareStrings(
    shareLyricsTitle = "Şarkı sözlerini paylaş",
    shareLyricsSubtitle = "Seçtiğin satırlar, kapakla birlikte bir kart üzerine yerleştirildi.",
    selectLinesHint = { n -> "En fazla $n satır seç" },
    selectedLinesCount = { c, m -> "$c/$m seçildi" },
    maxLinesLimitReached = { n -> "En fazla $n satır seçebilirsin" },
    formatVideo = "Video",
    formatImage = "Görsel",
    styleGradient = "Gradyan",
    styleAmbient = "Ambiyans",
    styleClassic = "Klasik",
    switchToCard = "Karta dönüştür",
    switchToStory = "Hikâyeye dönüştür",
    showSonataLogo = "Sonata logosunu göster",
    savedVideoToGallery = "Video Movies/Sonata klasörüne kaydedildi",
    failedToSaveVideo = "Video kaydedilemedi",
    renderingVideo = "Video hazırlanıyor…",
    shareLyricsAction = "Sözleri paylaş",
)

private val TurkishAudioOutputStrings = AudioOutputStrings(
    title = "Ses çıkışı",
    usersPhone = { name -> "$name’in Telefonu" },
    thisPhoneFallback = "Bu Telefon",
    playingHere = "Burada çalınıyor",
    tapToPlayHere = "Burada çalmak için dokun",
    castingTo = { name -> "$name cihazına yayınlanıyor" },
    castDevicesTitle = "Yayın Cihazları",
    castScanning = "Yayın cihazları aranıyor...",
    castNoDevices = "Yakında yayın cihazı bulunamadı",
    castDisconnect = "Yayını durdur",
    volumeLabel = "Ses Düzeyi",
    pcmSummary = { bits, rate -> "$bits-bit PCM • $rate" },
    pipelineSignalPathSubtitle = "Kod çözücüden çıkışa canlı sinyal yolu",
    stageTrackInfo = "Parça Bilgisi",
    stageDecoder = "Kod Çözücü",
    stageResampler = "Yeniden Örnekleyici",
    stageDsp = "DSP",
    fieldFormat = "Format",
    fieldBitDepth = "Bit Derinliği",
    fieldPcmDataRate = "PCM Veri Hızı",
    fieldChannels = "Kanallar",
    fieldDecoderName = "Kod Çözücü Adı",
    fieldOutputFormat = "Çıkış Formatı",
    fieldIoRate = "Giriş / Çıkış Hızı",
    fieldType = "Tür",
    fieldCutoffFrequency = "Kesim Frekansı",
    fieldQuality = "Kalite",
    resamplerNative = "Doğal (1:1 Doğrudan)",
    resamplerActive = "AudioFlinger Sinc",
    qualityBitExact = "Bit-Birebir",
    qualityHighPrecision = "32-bit Float / Yüksek",
    dspActiveEffects = "Etkin Efektler",
    dspPlaybackSpeed = { speed -> "Çalma Hızı ($speed)" },
    fieldTransport = "Aktarım",
    fieldOutputCodecHw = "Çıkış Kodeği / Donanım",
    usbBitPerfectTitle = "USB DAC Bit-Perfect (Android 14+)",
    usbBitPerfectDesc = "Doğrudan USB DAC çıkışı için Android mikserini ve yazılım DSP'lerini otomatik atla",
    bitPerfectActiveLabel = "Bit-Perfect Aktif",
    bitPerfectRateMatchedLabel = "Doğal Hız (Paylaşılan)",
    bitPerfectUnsupportedLabel = "Paylaşılan Mikser (Android 14+ USB DAC gerekir)",
    bitPerfectAutoBypassNote = "Bit-Perfect modunda EQ, normalizasyon, hız ve sessizlik atlama otomatik devre dışıdır",
    transportBluetoothA2dp = "Bluetooth A2DP",
    transportBluetoothLeAudio = "Bluetooth LE Audio (LC3)",
    transportBluetoothAsha = "Bluetooth ASHA",
    transportUsbDac = "USB Ses / DAC",
    transportWired35mm = "Kablolu 3.5mm",
    transportLineAnalog = "Hat Çıkışı (Analog)",
    transportLineDigital = "Hat Çıkışı (Dijital)",
    transportHdmi = "HDMI",
    transportSpeaker = "Hoparlör",
    transportFallback = "Ses Çıkışı",
    codecA2dpSystem = "A2DP (Sistem BT Kodeği)",
    stageSourceQuality = "Kaynak ve Kalite",
    stageDecoderOutput = "Çözücü ve Çıkış",
    stageMixerDsp = "Mikser ve DSP",
    pipelineTechnicalDetails = "Teknik Ayrıntılar",
    pipelineMixerCapability = "Mikser Yeteneği",
    pipelineDspStatus = "DSP Durumu",
    pipelineDspBypassedBitPerfect = "Bypass (Bit-Perfect nedeniyle)",
    pipelineDspClean = "Kapalı (Birebir)",
    pipelineDspBandsCount = { count -> "$count bant" },
    pipelineMixerNoUsb = "Paylaşılan mikser (USB DAC yok)",
    pipelineMixerHalLimit = "Bit-Perfect desteklenmiyor (HAL sınırı)",
    pipelineMixerBitPerfectReady = "UAC 2.0 Bit-Perfect hazır",
)

private val TurkishOnboardingStrings = OnboardingStrings(
    welcomeTitle = "Sonata'ya Hoş Geldin",
    welcomeSubtitle = "Yüksek kaliteli müzik, eşzamanlı sözler ve birlikte dinleme deneyimi.",
    displayNamePrompt = "Size nasıl hitap edelim?",
    displayNamePlaceholder = "Adınız",
    displayNameHelper = "Birlikte Dinle'yi kullandığınızda arkadaşlarınız bunu görür. Daha sonra Ayarlar'dan değiştirebilirsiniz.",
    nextButton = "İleri",
    connectYouTubeTitle = "YouTube hesabınızı bağlayın",
    connectYouTubeSubtitle = "Çalma listelerinizi, beğendiğiniz şarkıları ve size özel miksleri senkronize edin.",
    signInWithGoogle = "Google ile Giriş Yap",
    skipSignIn = "Girişi atla",
    localModeTitle = "Yerel Mod",
    localModeSubtitle = "Cihaz dosyaları ve kendi sunucularınla hesap bağlamadan dinle",
    orSignInWithService = "Veya bir müzik servisiyle giriş yap",
    streamingServicesTitle = "Müzik kaynağını seç",
    streamingServicesSubtitle = "Yerel Mod ile başla ya da YouTube Music, Tidal, Qobuz veya Deezer bağla. Her servisin akışı ve geçmişi tamamen ayrı kalır.",
    displayNameSettingTitle = "Görünen Ad",
    displayNameSettingDesc = "Cihaz etiketinizde ve Birlikte Dinle oturumlarında gösterilir",
    showWelcomeScreen = "Karşılama Ekranını Göster",
    showWelcomeScreenDesc = "2 adımlı karşılama akışını yeniden aç",
)

private val TurkishFontPickerStrings = FontPickerStrings(
    title = "Özel Yazı Tipi",
    subtitle = "Hazır fontlardan seçin, Google Fonts'tan indirin veya kendi dosyanızı içe aktarın.",
    searchPlaceholder = "Yazı tipi ara veya Google Fonts adı yaz…",
    importFontButton = ".ttf / .otf İçe Aktar",
    systemDefaultTitle = "Sistem Varsayılanı",
    systemDefaultSubtitle = "Cihazın varsayılan yazı tipi",
    sonataSansTitle = "Sonata Sans (Dahili)",
    sonataSansSubtitle = "Plus Jakarta Sans • Yerleşik",
    sectionInstalled = "Yüklü ve Özel",
    sectionCurated = "Popüler Yazı Tipleri",
    searchOnlineAction = { q -> "Google Fonts'tan \"$q\" indir" },
    downloading = "İndiriliyor…",
    downloaded = "İndirildi",
    imported = "İçe Aktarıldı",
    selected = "Seçili",
    deleteFont = "Yazı tipini sil",
    downloadFontFailed = "Yazı tipi indirilemedi",
    importFontFailed = "Geçersiz veya desteklenmeyen yazı tipi dosyası",
    fontImportedToast = { name -> "$name içe aktarıldı" },
    fontDownloadedToast = { name -> "$name indirildi" },
    sampleLyricLine1 = "Aa Bb Cc — Şarkı Sözü Önizlemesi",
    sampleLyricLine2 = "Her dizede net ve akıcı tipografi",
    noMatchingFonts = "Eşleşen yazı tipi bulunamadı",
    categoryAll = "Tümü",
    categorySans = "Sans",
    categorySerif = "Serif",
    categoryMono = "Mono",
    categoryCustom = "Özel",
    categoryDisplay = "Başlık",
    styleHints = mapOf(
        "inter" to "Temiz Neo-Grotesk",
        "plus_jakarta_sans" to "Modern Geometrik",
        "poppins" to "Samimi Geometrik",
        "montserrat" to "Kent Editoryal",
        "dm_sans" to "Keskin Minimalist",
        "outfit" to "Yuvarlatılmış Çağdaş",
        "space_grotesk" to "Teknik Geometrik",
        "manrope" to "Dengeli Nötr",
        "rubik" to "Yumuşak Köşeli",
        "nunito" to "Sıcak Yuvarlak",
        "raleway" to "İnce Başlık",
        "sora" to "İfadeli Modern",
        "urbanist" to "Düşük Kontrastlı Temiz",
        "bricolage_grotesque" to "Karakterli Başlık",
        "lora" to "Kaligrafik Serif",
        "playfair_display" to "Yüksek Kontrastlı Editoryal",
        "merriweather" to "Okunaklı Klasik",
        "cormorant_garamond" to "Zarif Edebi",
        "crimson_pro" to "Kitap Sıcaklığı",
        "eb_garamond" to "Zamansız Klasik",
        "libre_baskerville" to "Keskin Edebiyat",
        "fraunces" to "Yumuşak İfadeli Serif",
        "jetbrains_mono" to "Hassas Eşit Genişlik",
        "fira_code" to "Teknik Monospace",
    ),
)

private val TurkishOverhaulExtraStrings = OverhaulExtraStrings(
    sortMenuTitle = "Sırala",
    sortDateAdded = "Eklenme tarihi",
    sortDefaultOrder = "Varsayılan sıra",
    sortTitleAsc = "Alfabetik A-Z",
    sortTitleDesc = "Alfabetik Z-A",
    searchInPlaylist = "Listede ara",
    lyricsSourceLink = { src -> "Sözler: $src" },
)

private val TurkishSettingsV2Strings = SettingsV2Strings(
    catAppearancePerf = "Görünüm ve Performans",
    catPlaybackContent = "Oynatma ve İçerik",
    catDownloadsStorage = "İndirmeler ve Depolama",
    catIntegrations = "Entegrasyonlar",
    catDataUpdates = "Veri ve Güncellemeler",
    catWearOs = "Wear OS",
    catExtensions = "Eklentiler",
    wearPairingStatusTitle = "Saat Durumu",
    wearPairedCount = { n -> "$n eşleşmiş cihaz" },
    wearNotPaired = "Eşleşmiş saat yok",
    wearDataLayerActive = { names -> "Bağlı: $names" },
    wearFossOnlyNote = "Wear OS Veri Katmanı senkronizasyonu GMS sürümünde veya yerel Wi-Fi eşleştirme ile kullanılabilir.",
    wearSyncActionSubtitle = "6 haneli PIN ile YouTube Music oturumunuzu ve Connect eşleşmesini aktarın",
)

private val RussianLyricShareStrings = LyricShareStrings(
    shareLyricsTitle = "Поделиться текстом",
    shareLyricsSubtitle = "Выбранные строки размещены на карточке вместе с обложкой.",
    selectLinesHint = { n -> "Выберите до $n строк" },
    selectedLinesCount = { c, m -> "Выбрано $c/$m" },
    maxLinesLimitReached = { n -> "Можно выбрать до $n строк" },
    formatVideo = "Видео",
    formatImage = "Картинка",
    styleGradient = "Градиент",
    styleAmbient = "Эмбиент",
    styleClassic = "Классика",
    switchToCard = "В карточку",
    switchToStory = "В историю",
    showSonataLogo = "Показывать логотип Sonata",
    savedVideoToGallery = "Видео сохранено в Movies/Sonata",
    failedToSaveVideo = "Не удалось сохранить видео",
    renderingVideo = "Создание видео…",
    shareLyricsAction = "Поделиться текстом",
)

private val RussianAudioOutputStrings = AudioOutputStrings(
    title = "Аудиовыход",
    usersPhone = { name -> "Телефон ($name)" },
    thisPhoneFallback = "Этот телефон",
    playingHere = "Воспроизведение здесь",
    tapToPlayHere = "Нажмите для воспроизведения здесь",
    castingTo = { name -> "Трансляция на $name" },
    castDevicesTitle = "Устройства трансляции",
    castScanning = "Поиск устройств трансляции...",
    castNoDevices = "Устройства трансляции не найдены",
    castDisconnect = "Остановить трансляцию",
    volumeLabel = "Громкость",
    pcmSummary = { bits, rate -> "$bits-бит PCM • $rate" },
    pipelineSignalPathSubtitle = "Сигнальный путь от декодера к выходу",
    stageTrackInfo = "О треке",
    stageDecoder = "Декодер",
    stageResampler = "Ресемплер",
    stageDsp = "DSP",
    fieldFormat = "Формат",
    fieldBitDepth = "Разрядность",
    fieldPcmDataRate = "Поток PCM",
    fieldChannels = "Каналы",
    fieldDecoderName = "Декодер",
    fieldOutputFormat = "Выходной формат",
    fieldIoRate = "Вход / Выход",
    fieldType = "Тип",
    fieldCutoffFrequency = "Частота среза",
    fieldQuality = "Качество",
    resamplerNative = "Нативный (1:1 Без ресемплинга)",
    resamplerActive = "AudioFlinger Sinc",
    qualityBitExact = "Побитово точный",
    qualityHighPrecision = "32-бит Float / Высокое",
    dspActiveEffects = "Активные эффекты",
    dspPlaybackSpeed = { speed -> "Скорость ($speed)" },
    fieldTransport = "Транспорт",
    fieldOutputCodecHw = "Кодек вывода / Оборудование",
    usbBitPerfectTitle = "USB ЦАП Bit-Perfect (Android 14+)",
    usbBitPerfectDesc = "Обход микшера Android для прямого PCM вывода на USB ЦАП и авто-обход DSP",
    bitPerfectActiveLabel = "Bit-Perfect активен",
    bitPerfectRateMatchedLabel = "Частота 1:1 (общий)",
    bitPerfectUnsupportedLabel = "Общий микшер (нужен Android 14+ и USB ЦАП)",
    bitPerfectAutoBypassNote = "EQ, нормализация, скорость и пропуск тишины отключены в режиме Bit-Perfect",
    transportBluetoothA2dp = "Bluetooth A2DP",
    transportBluetoothLeAudio = "Bluetooth LE Audio (LC3)",
    transportBluetoothAsha = "Bluetooth ASHA",
    transportUsbDac = "USB Аудио / ЦАП",
    transportWired35mm = "Проводные 3,5 мм",
    transportLineAnalog = "Линейный выход (Аналог)",
    transportLineDigital = "Линейный выход (Цифра)",
    transportHdmi = "HDMI",
    transportSpeaker = "Динамик",
    transportFallback = "Аудиовыход",
    codecA2dpSystem = "A2DP (Системный BT-кодек)",
    stageSourceQuality = "Источник и качество",
    stageDecoderOutput = "Декодер и вывод",
    stageMixerDsp = "Микшер и DSP",
    pipelineTechnicalDetails = "Технические детали",
    pipelineMixerCapability = "Возможности микшера",
    pipelineDspStatus = "Статус DSP",
    pipelineDspBypassedBitPerfect = "Обход (Bit-Perfect)",
    pipelineDspClean = "Выкл. (Без изменений)",
    pipelineDspBandsCount = { count ->
        val mod10 = count % 10
        val mod100 = count % 100
        val unit = when {
            mod10 == 1 && mod100 != 11 -> "полоса"
            mod10 in 2..4 && mod100 !in 12..14 -> "полосы"
            else -> "полос"
        }
        "$count $unit"
    },
    pipelineMixerNoUsb = "Общий микшер (нет USB-ЦАП)",
    pipelineMixerHalLimit = "Bit-Perfect не поддерживается (ограничение HAL)",
    pipelineMixerBitPerfectReady = "UAC 2.0 Bit-Perfect готов",
)

private val RussianOnboardingStrings = OnboardingStrings(
    welcomeTitle = "Добро пожаловать в Sonata",
    welcomeSubtitle = "Музыка в высоком качестве, синхронный текст и совместное прослушивание.",
    displayNamePrompt = "Как к вам обращаться?",
    displayNamePlaceholder = "Ваше имя",
    displayNameHelper = "Друзья видят это имя в режиме «Слушать вместе». Его можно изменить позже в настройках.",
    nextButton = "Далее",
    connectYouTubeTitle = "Подключите аккаунт YouTube",
    connectYouTubeSubtitle = "Синхронизируйте плейлисты, любимые треки и персональные миксы.",
    signInWithGoogle = "Войти через Google",
    skipSignIn = "Пропустить вход",
    localModeTitle = "Локальный режим",
    localModeSubtitle = "Слушайте файлы устройства и личные серверы без облачных аккаунтов",
    orSignInWithService = "Или войдите через музыкальный сервис",
    streamingServicesTitle = "Выберите источник музыки",
    streamingServicesSubtitle = "Начните в локальном режиме или подключите YouTube Music, Tidal или Qobuz. Ленты и история полностью изолированы.",
    displayNameSettingTitle = "Отображаемое имя",
    displayNameSettingDesc = "Используется для имени устройства и совместного прослушивания",
    showWelcomeScreen = "Показать экран приветствия",
    showWelcomeScreenDesc = "Повторить двухэтапное приветствие",
)

private val RussianFontPickerStrings = FontPickerStrings(
    title = "Шрифт текста",
    subtitle = "Выберите готовый шрифт, скачайте из Google Fonts или импортируйте свой.",
    searchPlaceholder = "Поиск шрифтов или имя в Google Fonts…",
    importFontButton = "Импорт .ttf / .otf",
    systemDefaultTitle = "Системный",
    systemDefaultSubtitle = "Шрифт устройства по умолчанию",
    sonataSansTitle = "Sonata Sans (Встроенный)",
    sonataSansSubtitle = "Plus Jakarta Sans • Встроенный",
    sectionInstalled = "Установленные и свои",
    sectionCurated = "Популярные шрифты",
    searchOnlineAction = { q -> "Скачать «$q» из Google Fonts" },
    downloading = "Загрузка…",
    downloaded = "Скачано",
    imported = "Импортировано",
    selected = "Выбран",
    deleteFont = "Удалить шрифт",
    downloadFontFailed = "Не удалось скачать шрифт",
    importFontFailed = "Неверный или неподдерживаемый файл шрифта",
    fontImportedToast = { name -> "Импортирован $name" },
    fontDownloadedToast = { name -> "Скачан $name" },
    sampleLyricLine1 = "Аа Бб Вв — Предпросмотр текста",
    sampleLyricLine2 = "Чистая типографика в каждой строке",
    noMatchingFonts = "Подходящих шрифтов не найдено",
    categoryAll = "Все",
    categorySans = "Без засечек",
    categorySerif = "С засечками",
    categoryMono = "Моно",
    categoryCustom = "Свои",
    categoryDisplay = "Акцидентный",
    styleHints = mapOf(
        "inter" to "Чистый неогротеск",
        "plus_jakarta_sans" to "Современная геометрия",
        "poppins" to "Дружелюбная геометрия",
        "montserrat" to "Городской редакционный",
        "dm_sans" to "Чёткий минимализм",
        "outfit" to "Округлый современный",
        "space_grotesk" to "Техно-геометрический",
        "manrope" to "Сбалансированный нейтральный",
        "rubik" to "Мягкие углы",
        "nunito" to "Тёплый округлый",
        "raleway" to "Лёгкий акцидентный",
        "sora" to "Выразительный современный",
        "urbanist" to "Чистый малоконтрастный",
        "bricolage_grotesque" to "Характерный акцидентный",
        "lora" to "Каллиграфическая антиква",
        "playfair_display" to "Контрастный журнальный",
        "merriweather" to "Читаемая классика",
        "cormorant_garamond" to "Изысканный литературный",
        "crimson_pro" to "Книжная теплота",
        "eb_garamond" to "Вневременная классика",
        "libre_baskerville" to "Чёткий литературный",
        "fraunces" to "Мягкая выразительная антиква",
        "jetbrains_mono" to "Точный моноширинный",
        "fira_code" to "Технический моноширинный",
    ),
)

private val RussianOverhaulExtraStrings = OverhaulExtraStrings(
    sortMenuTitle = "Сортировка",
    sortDateAdded = "Дата добавления",
    sortDefaultOrder = "По умолчанию",
    sortTitleAsc = "По алфавиту А–Я",
    sortTitleDesc = "По алфавиту Я–А",
    searchInPlaylist = "Поиск в списке",
    lyricsSourceLink = { src -> "Текст: $src" },
)

private val RussianSettingsV2Strings = SettingsV2Strings(
    catAppearancePerf = "Внешний вид и производительность",
    catPlaybackContent = "Воспроизведение и контент",
    catDownloadsStorage = "Загрузки и хранилище",
    catIntegrations = "Интеграции",
    catDataUpdates = "Данные и обновления",
    catWearOs = "Wear OS",
    catExtensions = "Расширения",
    wearPairingStatusTitle = "Статус часов",
    wearPairedCount = { n -> "Подключено устройств: $n" },
    wearNotPaired = "Часы не подключены",
    wearDataLayerActive = { names -> "Подключено: $names" },
    wearFossOnlyNote = "Синхронизация Wear OS Data Layer доступна в сборке GMS или через локальную сеть Wi-Fi.",
    wearSyncActionSubtitle = "Передача сессии YouTube Music и привязки Connect по 6-значному PIN-коду",
)

private val EnglishAccountArtistsStrings = AccountArtistsStrings(
    followedArtistsTitle = "Followed Artists",
    followedArtistsSubtitle = "Artists you follow on your active streaming service",
    followedArtistsCount = { count -> if (count == 1) "1 artist" else "$count artists" },
    followedArtistsEmptyTitle = "No followed artists yet",
    followedArtistsEmptySubtitle = "Follow artists you love and they will appear here across your account.",
    followedArtistsSignInHint = "Sign in to sync and manage your followed artists.",
    unfollow = "Unfollow",
    followArtistCd = { name -> "Follow $name" },
    unfollowArtistCd = { name -> "Unfollow $name" },
    followedArtistStatus = { name -> "Following $name" },
    unfollowedArtistStatus = { name -> "Unfollowed $name" },
    artistFollowUpdateFailed = "Could not update artist follow status",
    streamingPlatformsTitle = "Streaming Platforms",
    streamingPlatformsSubtitle = "Switch your active catalog or connect an account",
    providerStatusActive = "Active",
    providerStatusSwitch = "Switch",
    providerStatusSignIn = "Sign in",
    providerStatusConnected = "Connected",
    releasesCount = { count -> if (count == 1) "1 release" else "$count releases" },
)

private val TurkishAccountArtistsStrings = AccountArtistsStrings(
    followedArtistsTitle = "Takip Edilen Sanatçılar",
    followedArtistsSubtitle = "Aktif müzik servisinde takip ettiğin sanatçılar",
    followedArtistsCount = { count -> "$count sanatçı" },
    followedArtistsEmptyTitle = "Henüz takip edilen sanatçı yok",
    followedArtistsEmptySubtitle = "Sevdiğin sanatçıları takip et, hesabınla birlikte burada görünsünler.",
    followedArtistsSignInHint = "Takip ettiğin sanatçıları senkronize etmek ve yönetmek için giriş yap.",
    unfollow = "Takibi bırak",
    followArtistCd = { name -> "$name sanatçısını takip et" },
    unfollowArtistCd = { name -> "$name takibini bırak" },
    followedArtistStatus = { name -> "$name takip ediliyor" },
    unfollowedArtistStatus = { name -> "$name takipten çıkarıldı" },
    artistFollowUpdateFailed = "Sanatçı takip durumu güncellenemedi",
    streamingPlatformsTitle = "Müzik Platformları",
    streamingPlatformsSubtitle = "Aktif kataloğunu değiştir veya hesap bağla",
    providerStatusActive = "Aktif",
    providerStatusSwitch = "Geç",
    providerStatusSignIn = "Giriş yap",
    providerStatusConnected = "Bağlı",
    releasesCount = { count -> "$count yayın" },
)

private val RussianAccountArtistsStrings = AccountArtistsStrings(
    followedArtistsTitle = "Отслеживаемые исполнители",
    followedArtistsSubtitle = "Исполнители, на которых вы подписаны в активном сервисе",
    followedArtistsCount = { count -> ruPlural(count, "исполнитель", "исполнителя", "исполнителей") },
    followedArtistsEmptyTitle = "Пока нет отслеживаемых исполнителей",
    followedArtistsEmptySubtitle = "Подпишитесь на любимых исполнителей, и они появятся здесь.",
    followedArtistsSignInHint = "Войдите, чтобы синхронизировать подписки на исполнителей.",
    unfollow = "Отписаться",
    followArtistCd = { name -> "Подписаться на $name" },
    unfollowArtistCd = { name -> "Отписаться от $name" },
    followedArtistStatus = { name -> "Вы подписались на $name" },
    unfollowedArtistStatus = { name -> "Вы отписались от $name" },
    artistFollowUpdateFailed = "Не удалось обновить статус подписки",
    streamingPlatformsTitle = "Стриминговые платформы",
    streamingPlatformsSubtitle = "Переключите активный каталог или подключите аккаунт",
    providerStatusActive = "Активен",
    providerStatusSwitch = "Переключить",
    providerStatusSignIn = "Войти",
    providerStatusConnected = "Подключён",
    releasesCount = { count -> ruPlural(count, "релиз", "релиза", "релизов") },
)

private val EnglishLyricsProviderStrings = LyricsProviderStrings(
    lyricsProviderAction = "Provider",
    lyricsProviderButtonCd = "Choose lyrics provider",
    lyricsProviderSheetTitle = "Lyrics Provider",
    lyricsProviderSheetSubtitle = "Select timed lyrics from available providers",
    lyricsProviderLoading = "Checking lyrics providers…",
    lyricsProviderFetchingMore = "Checking more providers…",
    lyricsSyncWordSynced = "Word-synced",
    lyricsSyncLineSynced = "Synced",
    lyricsSyncPlain = "Plain",
    lyricsSyncAuto = "Auto",
    lyricsProviderLineCount = { count -> if (count == 1) "1 line" else "$count lines" },
    lyricsProviderEmpty = "No lyrics returned by any provider",
    lyricsProviderNoLyricsFrom = { provider -> "No lyrics from $provider" },
    lyricsProviderActive = "Active",
    lyricsProviderSelectedCd = "Selected provider",
    lyricsProviderPriorityHint = "Reorder providers by priority. Top provider is used first; if unavailable, Sonata falls back down the list.",
    lyricsProviderMoveUpCd = "Move provider up",
    lyricsProviderMoveDownCd = "Move provider down",
    lyricsProviderUnavailableShort = "No lyrics for this track",
    lyricsProviderResetOrder = "Reset order",
)

private val TurkishLyricsProviderStrings = LyricsProviderStrings(
    lyricsProviderAction = "Kaynak",
    lyricsProviderButtonCd = "Şarkı sözü kaynağını seç",
    lyricsProviderSheetTitle = "Şarkı Sözü Kaynağı",
    lyricsProviderSheetSubtitle = "Mevcut kaynaklardan eşzamanlı şarkı sözü seç",
    lyricsProviderLoading = "Şarkı sözü kaynakları aranıyor…",
    lyricsProviderFetchingMore = "Diğer kaynaklar kontrol ediliyor…",
    lyricsSyncWordSynced = "Kelime Eşzamanlı",
    lyricsSyncLineSynced = "Eşzamanlı",
    lyricsSyncPlain = "Düz metin",
    lyricsSyncAuto = "Otomatik",
    lyricsProviderLineCount = { count -> "$count satır" },
    lyricsProviderEmpty = "Hiçbir kaynaktan şarkı sözü bulunamadı",
    lyricsProviderNoLyricsFrom = { provider -> "$provider kaynağında söz bulunamadı" },
    lyricsProviderActive = "Aktif",
    lyricsProviderSelectedCd = "Seçili kaynak",
    lyricsProviderPriorityHint = "Sağlayıcıları önceliğe göre sırala. En üstteki kullanılır; yoksa sıradakine geçilir.",
    lyricsProviderMoveUpCd = "Yukarı taşı",
    lyricsProviderMoveDownCd = "Aşağı taşı",
    lyricsProviderUnavailableShort = "Bu şarkıda söz yok",
    lyricsProviderResetOrder = "Sırayı sıfırla",
)

private val RussianLyricsProviderStrings = LyricsProviderStrings(
    lyricsProviderAction = "Источник",
    lyricsProviderButtonCd = "Выбрать источник текста",
    lyricsProviderSheetTitle = "Источник текста",
    lyricsProviderSheetSubtitle = "Выберите синхронизированный текст из доступных источников",
    lyricsProviderLoading = "Поиск источников текста…",
    lyricsProviderFetchingMore = "Проверка других источников…",
    lyricsSyncWordSynced = "По словам",
    lyricsSyncLineSynced = "Синхронный",
    lyricsSyncPlain = "Обычный",
    lyricsSyncAuto = "Авто",
    lyricsProviderLineCount = { count -> ruPlural(count, "строка", "строки", "строк") },
    lyricsProviderEmpty = "Ни один источник не вернул текст",
    lyricsProviderNoLyricsFrom = { provider -> "Нет текста от $provider" },
    lyricsProviderActive = "Активен",
    lyricsProviderSelectedCd = "Выбранный источник",
    lyricsProviderPriorityHint = "Настройте порядок источников. Используется верхний; если текста нет, Sonata перейдёт к следующему.",
    lyricsProviderMoveUpCd = "Переместить выше",
    lyricsProviderMoveDownCd = "Переместить ниже",
    lyricsProviderUnavailableShort = "Нет текста для этого трека",
    lyricsProviderResetOrder = "Сбросить порядок",
)

private val EnglishProviderAuthAndDownloadStrings = ProviderAuthAndDownloadStrings(
    extensionTokenAction = "Token",
    providerAuthDeezerSubtitle = "Hi-Fi / FLAC Account",
    providerAuthTidalSubtitle = "Hi-Res FLAC / Lossless",
    providerAuthYtmSubtitle = "YouTube Music Catalog",
    providerAuthChoosePlatformTitle = "Choose a Platform",
    providerAuthChoosePlatformSubtitle = "Select the music service you want to sign in with",
    providerAuthSwitchAccount = "Switch Account",
    providerAuthConnectedBadge = "Connected",
    providerAuthAutoDetected = "Existing session detected, signing in…",
    providerAuthAlreadyLoggedInHint = "Deezer is already signed in inside the browser.",
    providerAuthUseCurrentSession = "Use current session",
    providerAuthResetWebSession = "Reset & sign in fresh",
    providerAuthArlCookie = "ARL Cookie",
    providerAuthWebSignIn = "Web Sign-In",
    providerAuthArlToken = "ARL Token",
    providerAuthDeezerArlHint = "Paste your Deezer `arl` cookie value from deezer.com browser cookies to sign in directly.",
    providerAuthDeezerArlLabel = "Deezer ARL Token",
    providerAuthQobuzSubtitle = "Hi-Res FLAC Account",
    providerAuthWebSso = "Web / SSO",
    providerAuthEmailPassword = "Email & Password",
    providerAuthEmailOrUsername = "Email or Username",
    providerAuthPassword = "Password",
    providerAuthQobuzTokenLabel = "User Auth Token (user_auth_token)",
    providerAuthDeviceCode = "Device Code",
    providerAuthOpenTidalLink = "Open link.tidal.com",
    providerAuthWaitingConfirmation = "Waiting for confirmation…",
    providerAuthStartFailed = { provider -> "Could not start $provider sign-in" },
    providerAuthFailed = { provider -> "$provider sign-in failed" },
    providerAuthDeviceStartFailed = { provider -> "Could not start $provider device sign-in" },
    providerAuthTokenFailed = { provider -> "$provider token sign-in failed" },
    dlLosslessFlac = "Lossless FLAC",
    dlLosslessFlacDesc = "Lossless FLAC via enabled stream extensions, with fallback to highest built-in quality",
    dlLosslessFlacSize = "~25–45 MB / song",
    dlHighestDesc = "Best available AAC 320 kbps or Extreme Opus",
    dlHighestSize = "~8.5 MB / song",
    dlHighDesc = "High-bitrate Opus / AAC",
    dlHighSize = "~5.5 MB / song",
    dlStandardDesc = "Balanced audio quality and storage use",
    dlStandardSize = "~3.6 MB / song",
    dlLowDesc = "Smallest file size for large offline libraries",
    dlLowSize = "~1.8 MB / song",
    moodFeelingBlue = "Feeling Blue",
    moodHeartbreak = "Heartbreak",
)

private val TurkishProviderAuthAndDownloadStrings = ProviderAuthAndDownloadStrings(
    extensionTokenAction = "Jeton",
    providerAuthDeezerSubtitle = "Hi-Fi / FLAC Hesabı",
    providerAuthTidalSubtitle = "Hi-Res FLAC / Kayıpsız",
    providerAuthYtmSubtitle = "YouTube Music Kataloğu",
    providerAuthChoosePlatformTitle = "Platform Seçin",
    providerAuthChoosePlatformSubtitle = "Giriş yapmak istediğiniz müzik servisini seçin",
    providerAuthSwitchAccount = "Farklı Hesap",
    providerAuthConnectedBadge = "Bağlı",
    providerAuthAutoDetected = "Açık oturum algılandı, giriş yapılıyor…",
    providerAuthAlreadyLoggedInHint = "Deezer tarayıcı içinde zaten giriş yapılı.",
    providerAuthUseCurrentSession = "Mevcut oturumu kullan",
    providerAuthResetWebSession = "Sıfırla ve yeniden giriş yap",
    providerAuthArlCookie = "ARL Çerezi",
    providerAuthWebSignIn = "Web Girişi",
    providerAuthArlToken = "ARL Jetonu",
    providerAuthDeezerArlHint = "Doğrudan giriş yapmak için deezer.com tarayıcı çerezlerinden Deezer `arl` değerini yapıştır.",
    providerAuthDeezerArlLabel = "Deezer ARL Jetonu",
    providerAuthQobuzSubtitle = "Hi-Res FLAC Hesabı",
    providerAuthWebSso = "Web / SSO",
    providerAuthEmailPassword = "E-posta ve Parola",
    providerAuthEmailOrUsername = "E-posta veya Kullanıcı Adı",
    providerAuthPassword = "Parola",
    providerAuthQobuzTokenLabel = "Kullanıcı Jetonu (user_auth_token)",
    providerAuthDeviceCode = "Cihaz Kodu",
    providerAuthOpenTidalLink = "link.tidal.com'u Aç",
    providerAuthWaitingConfirmation = "Onay bekleniyor…",
    providerAuthStartFailed = { provider -> "$provider girişi başlatılamadı" },
    providerAuthFailed = { provider -> "$provider girişi başarısız" },
    providerAuthDeviceStartFailed = { provider -> "$provider cihaz girişi başlatılamadı" },
    providerAuthTokenFailed = { provider -> "$provider jeton girişi başarısız" },
    dlLosslessFlac = "Kayıpsız FLAC",
    dlLosslessFlacDesc = "Etkin akış eklentileriyle kayıpsız FLAC; bulunamazsa en yüksek yerleşik kalite",
    dlLosslessFlacSize = "~25–45 MB / parça",
    dlHighestDesc = "Mevcut en iyi 320 kbps AAC veya Extreme Opus",
    dlHighestSize = "~8,5 MB / parça",
    dlHighDesc = "Yüksek bit hızlı Opus / AAC",
    dlHighSize = "~5,5 MB / parça",
    dlStandardDesc = "Dengeli ses kalitesi ve depolama kullanımı",
    dlStandardSize = "~3,6 MB / parça",
    dlLowDesc = "Büyük çevrimdışı arşivler için en küçük dosya boyutu",
    dlLowSize = "~1,8 MB / parça",
    moodFeelingBlue = "Hüzünlü",
    moodHeartbreak = "Kalp Kırıklığı",
)

private val RussianProviderAuthAndDownloadStrings = ProviderAuthAndDownloadStrings(
    extensionTokenAction = "Токен",
    providerAuthDeezerSubtitle = "Аккаунт Hi-Fi / FLAC",
    providerAuthTidalSubtitle = "Hi-Res FLAC / Без потерь",
    providerAuthYtmSubtitle = "Каталог YouTube Music",
    providerAuthChoosePlatformTitle = "Выберите платформу",
    providerAuthChoosePlatformSubtitle = "Выберите музыкальный сервис для входа",
    providerAuthSwitchAccount = "Другой аккаунт",
    providerAuthConnectedBadge = "Подключено",
    providerAuthAutoDetected = "Найдена активная сессия, выполняется вход…",
    providerAuthAlreadyLoggedInHint = "В браузере уже выполнен вход в Deezer.",
    providerAuthUseCurrentSession = "Использовать сессию",
    providerAuthResetWebSession = "Сбросить и войти заново",
    providerAuthArlCookie = "Cookie ARL",
    providerAuthWebSignIn = "Вход через веб",
    providerAuthArlToken = "Токен ARL",
    providerAuthDeezerArlHint = "Вставьте значение cookie `arl` с сайта deezer.com из браузера для прямого входа.",
    providerAuthDeezerArlLabel = "Токен Deezer ARL",
    providerAuthQobuzSubtitle = "Аккаунт Hi-Res FLAC",
    providerAuthWebSso = "Веб / SSO",
    providerAuthEmailPassword = "Почта и пароль",
    providerAuthEmailOrUsername = "Email или имя пользователя",
    providerAuthPassword = "Пароль",
    providerAuthQobuzTokenLabel = "Токен авторизации (user_auth_token)",
    providerAuthDeviceCode = "Код устройства",
    providerAuthOpenTidalLink = "Открыть link.tidal.com",
    providerAuthWaitingConfirmation = "Ожидание подтверждения…",
    providerAuthStartFailed = { provider -> "Не удалось начать вход в $provider" },
    providerAuthFailed = { provider -> "Ошибка входа в $provider" },
    providerAuthDeviceStartFailed = { provider -> "Не удалось начать вход по коду $provider" },
    providerAuthTokenFailed = { provider -> "Ошибка входа по токену $provider" },
    dlLosslessFlac = "Без потерь (FLAC)",
    dlLosslessFlacDesc = "FLAC без потерь через подключённые расширения с откатом к максимальному встроенному качеству",
    dlLosslessFlacSize = "~25–45 МБ / трек",
    dlHighestDesc = "Лучший доступный AAC 320 кбит/с или Extreme Opus",
    dlHighestSize = "~8,5 МБ / трек",
    dlHighDesc = "Высокий битрейт Opus / AAC",
    dlHighSize = "~5,5 МБ / трек",
    dlStandardDesc = "Баланс качества звука и объёма памяти",
    dlStandardSize = "~3,6 МБ / трек",
    dlLowDesc = "Минимальный размер файла для больших офлайн-библиотек",
    dlLowSize = "~1,8 МБ / трек",
    moodFeelingBlue = "Грусть",
    moodHeartbreak = "Разбитое сердце",
)

/**
 * UI string table shared across all Sonata Android screens, menus, dialogs, and settings.
 *
 * Split across sub-records to stay well below the JVM 255-parameter constructor limit
 * while keeping flat property accessors for every UI caller.
 */
data class SonataStrings(
    val common: CommonStrings,
    val feed: FeedStrings,
    val player: PlayerStrings,
    val settings: SettingsStrings,
    val discord: DiscordStrings,
    val eq: EqStrings,
    val smartSync: SmartSyncStrings,
    val servers: ServerStrings = EnglishServerStrings,
    val themes: ThemeOverhaulStrings = EnglishThemeOverhaulStrings,
    val lyricShare: LyricShareStrings = EnglishLyricShareStrings,
    val audioOutput: AudioOutputStrings = EnglishAudioOutputStrings,
    val onboarding: OnboardingStrings = EnglishOnboardingStrings,
    val fontPicker: FontPickerStrings = EnglishFontPickerStrings,
    val overhaulExtra: OverhaulExtraStrings = EnglishOverhaulExtraStrings,
    val settingsV2: SettingsV2Strings = EnglishSettingsV2Strings,
    val widget: WidgetStrings = EnglishWidgetStrings,
    val accountArtists: AccountArtistsStrings = EnglishAccountArtistsStrings,
    val lyricsProvider: LyricsProviderStrings = EnglishLyricsProviderStrings,
    val providerAuth: ProviderAuthAndDownloadStrings = EnglishProviderAuthAndDownloadStrings,
) {
    val tabHome: String get() = common.tabHome
    val tabExplore: String get() = common.tabExplore
    val tabRadio: String get() = common.tabRadio
    val tabLibrary: String get() = common.tabLibrary
    val tabSearch: String get() = common.tabSearch
    val play: String get() = common.play
    val pause: String get() = common.pause
    val shuffle: String get() = common.shuffle
    val radio: String get() = common.radio
    val save: String get() = common.save
    val saved: String get() = common.saved
    val download: String get() = common.download
    val downloaded: String get() = common.downloaded
    val share: String get() = common.share
    val close: String get() = common.close
    val cancel: String get() = common.cancel
    val back: String get() = common.back
    val clear: String get() = common.clear
    val done: String get() = common.done
    val retry: String get() = common.retry
    val refresh: String get() = common.refresh
    val seeAll: String get() = common.seeAll
    val signIn: String get() = common.signIn
    val signOut: String get() = common.signOut
    val account: String get() = common.account
    val remove: String get() = common.remove
    val create: String get() = common.create
    val ok: String get() = common.ok
    val reset: String get() = common.reset
    val off: String get() = common.off
    val homeHeading: String get() = common.homeHeading
    val exploreHeading: String get() = common.exploreHeading
    val radioHeading: String get() = common.radioHeading
    val libraryHeading: String get() = common.libraryHeading
    val searchPlaceholder: String get() = common.searchPlaceholder
    val notSignedInStatus: String get() = common.notSignedInStatus
    val playSongsToBuildHistory: String get() = common.playSongsToBuildHistory
    val noDownloadsYet: String get() = common.noDownloadsYet
    val noDownloadsHint: String get() = common.noDownloadsHint
    val playAll: String get() = common.playAll
    val downloadAll: String get() = common.downloadAll
    val removeDownload: String get() = common.removeDownload
    val removeAllDownloads: String get() = common.removeAllDownloads
    val removePlaylistDownloads: String get() = common.removePlaylistDownloads
    val removedPlaylistDownloads: (Int) -> String get() = common.removedPlaylistDownloads
    val topSongs: String get() = common.topSongs
    val releases: String get() = common.releases
    val fansMightLike: String get() = common.fansMightLike
    val aboutArtist: String get() = common.aboutArtist
    val subscribe: String get() = common.subscribe
    val subscribed: String get() = common.subscribed
    val addedArtistToast: (String) -> String get() = common.addedArtistToast
    val removedArtistToast: (String) -> String get() = common.removedArtistToast
    val emptyCollection: String get() = common.emptyCollection
    val newPlaylist: String get() = common.newPlaylist
    val createPlaylist: String get() = common.createPlaylist
    val editPlaylist: String get() = common.editPlaylist
    val deletePlaylist: String get() = common.deletePlaylist
    val deletePlaylistConfirmTitle: String get() = common.deletePlaylistConfirmTitle
    val deletePlaylistConfirmMessage: (String) -> String get() = common.deletePlaylistConfirmMessage
    val deleteAction: String get() = common.deleteAction
    val playlistDeletedStatus: (String) -> String get() = common.playlistDeletedStatus
    val failedDeletePlaylist: String get() = common.failedDeletePlaylist
    val playlistName: String get() = common.playlistName
    val playlistDescription: String get() = common.playlistDescription
    val playlistPrivacy: String get() = common.playlistPrivacy
    val privacyKeep: String get() = common.privacyKeep
    val privacyPrivate: String get() = common.privacyPrivate
    val privacyUnlisted: String get() = common.privacyUnlisted
    val privacyPublic: String get() = common.privacyPublic
    val changeCover: String get() = common.changeCover
    val coverSelected: String get() = common.coverSelected
    val saving: String get() = common.saving
    val editPlaylistHint: String get() = common.editPlaylistHint
    val updateAvailable: String get() = common.updateAvailable
    val downloadNow: String get() = common.downloadNow
    val installNow: String get() = common.installNow
    val later: String get() = common.later
    val downloadingApk: String get() = common.downloadingApk
    val offlineLibrary: String get() = common.offlineLibrary
    val offlinePlaylist: String get() = common.offlinePlaylist
    val artistDefault: String get() = common.artistDefault
    val unknownArtist: String get() = common.unknownArtist
    val unknownAlbum: String get() = common.unknownAlbum
    val variousArtists: String get() = common.variousArtists
    val unknownTrack: String get() = common.unknownTrack
    val badgeLocal: String get() = common.badgeLocal
    val nothingToUpdate: String get() = common.nothingToUpdate
    val signInToEditPlaylists: String get() = common.signInToEditPlaylists
    val selectAtLeastOnePlaylist: String get() = common.selectAtLeastOnePlaylist
    val playlistNameEmpty: String get() = common.playlistNameEmpty
    val noProviderMatchFound: String get() = common.noProviderMatchFound
    val failedUpdatePlaylist: String get() = common.failedUpdatePlaylist
    val failedCreatePlaylist: String get() = common.failedCreatePlaylist
    val failedUploadCover: String get() = common.failedUploadCover
    val updatedPlaylistAndCover: String get() = common.updatedPlaylistAndCover
    val updatedPlaylistCover: String get() = common.updatedPlaylistCover
    val updatedPlaylist: String get() = common.updatedPlaylist
    val addingToPlaylistStatus: String get() = common.addingToPlaylistStatus
    val creatingPlaylistStatus: (String) -> String get() = common.creatingPlaylistStatus
    val createdPlaylistStatus: (String) -> String get() = common.createdPlaylistStatus
    val addedSingleTrackToPlaylists: (String, Int) -> String get() = common.addedSingleTrackToPlaylists
    val addedTracksToPlaylistsCount: (Int, Int) -> String get() = common.addedTracksToPlaylistsCount
    val addedToSomePlaylists: (Int, Int) -> String get() = common.addedToSomePlaylists
    val alreadyInPlaylist: String get() = common.alreadyInPlaylist
    val alreadyAddedBadge: String get() = common.alreadyAddedBadge
    val couldNotAddToPlaylist: String get() = common.couldNotAddToPlaylist
    val removedFromPlaylistStatus: String get() = common.removedFromPlaylistStatus
    val couldNotRemoveFromPlaylist: String get() = common.couldNotRemoveFromPlaylist
    val noTracksInCollection: (String) -> String get() = common.noTracksInCollection
    val loadingNamedStatus: (String) -> String get() = common.loadingNamedStatus
    val openingNamedStatus: (String) -> String get() = common.openingNamedStatus
    val tracksInCollectionStatus: (Int, String) -> String get() = common.tracksInCollectionStatus
    val offlineSongsCount: (Int) -> String get() = common.offlineSongsCount
    val offlinePlaylistSongsCount: (Int) -> String get() = common.offlinePlaylistSongsCount
    val downloadedSongsCount: (Int) -> String get() = common.downloadedSongsCount
    val pinned: String get() = common.pinned
    val pinToLibrary: String get() = common.pinToLibrary
    val unpinFromLibrary: String get() = common.unpinFromLibrary
    val addToLibrary: String get() = common.addToLibrary
    val removeFromLibrary: String get() = common.removeFromLibrary
    val pinnedStatus: (String) -> String get() = common.pinnedStatus
    val unpinnedStatus: (String) -> String get() = common.unpinnedStatus
    val addedToLibraryStatus: (String) -> String get() = common.addedToLibraryStatus
    val removedFromLibraryStatus: (String) -> String get() = common.removedFromLibraryStatus
    val removeFromLastPlayed: String get() = common.removeFromLastPlayed
    val playing: String get() = common.playing
    val paused: String get() = common.paused
    val trackOptions: String get() = common.trackOptions
    val clearSearch: String get() = common.clearSearch
    val selectedTracks: String get() = common.selectedTracks
    val saveToPlaylists: String get() = common.saveToPlaylists
    val selected: String get() = common.selected
    val couldNotReadImage: String get() = common.couldNotReadImage
    val savedImageToGallery: String get() = common.savedImageToGallery
    val failedToSaveImage: String get() = common.failedToSaveImage
    val showLess: String get() = common.showLess
    val showMore: String get() = common.showMore
    val shareArtist: String get() = common.shareArtist
    val playPopularTracks: String get() = common.playPopularTracks
    val playSample: String get() = common.playSample
    val following: String get() = common.following
    val follow: String get() = common.follow
    val activeDownloadsHeader: (Int) -> String get() = common.activeDownloadsHeader
    val cancelDownload: String get() = common.cancelDownload
    val deleteDownload: String get() = common.deleteDownload
    val wifiOnlyChip: (Boolean) -> String get() = common.wifiOnlyChip
    val tracksCountWithDuration: (Int, Long) -> String get() = common.tracksCountWithDuration
    val shareTrackCountBadge: (Int) -> String get() = common.shareTrackCountBadge
    val shareEyebrowSong: String get() = common.shareEyebrowSong
    val shareEyebrowAlbum: String get() = common.shareEyebrowAlbum
    val shareEyebrowPlaylist: String get() = common.shareEyebrowPlaylist
    val shareEyebrowArtist: String get() = common.shareEyebrowArtist
    val ytmWebViewRendererGoneTitle: String get() = common.ytmWebViewRendererGoneTitle
    val ytmWebViewRendererGoneBody: String get() = common.ytmWebViewRendererGoneBody
    val ytmWebViewUnavailableTitle: String get() = common.ytmWebViewUnavailableTitle
    val ytmWebViewUnavailableBody: String get() = common.ytmWebViewUnavailableBody
    val updateSignatureMismatch: String get() = common.updateSignatureMismatch
    val quickToggleGlass: String get() = common.quickToggleGlass
    val quickToggleMotionArt: String get() = common.quickToggleMotionArt
    val quickToggleLight: String get() = common.quickToggleLight
    val quickToggleDark: String get() = common.quickToggleDark
    val quickToggleAuto: String get() = common.quickToggleAuto
    val translationLangName: (String) -> String get() = common.translationLangName
    val importPlaylist: String get() = common.importPlaylist
    val exportM3u8: String get() = common.exportM3u8
    val exportJson: String get() = common.exportJson
    val removeDuplicates: String get() = common.removeDuplicates
    val playlistExported: (String, String) -> String get() = common.playlistExported
    val playlistExportFailed: (String) -> String get() = common.playlistExportFailed
    val playlistImported: (String, Int) -> String get() = common.playlistImported
    val playlistImportFailed: (String) -> String get() = common.playlistImportFailed
    val playlistImportTooLarge: String get() = common.playlistImportTooLarge
    val playlistDedupRemoved: (Int) -> String get() = common.playlistDedupRemoved
    val playlistDedupNone: String get() = common.playlistDedupNone
    val playlistDedupPersonalOnly: String get() = common.playlistDedupPersonalOnly
    val importedPlaylistDefaultName: String get() = common.importedPlaylistDefaultName

    val topPicksForYou: String get() = feed.topPicksForYou
    val lastPlayed: String get() = feed.lastPlayed
    val quickPicks: String get() = feed.quickPicks
    val recentSearches: String get() = feed.recentSearches
    val listeningHistory: String get() = feed.listeningHistory
    val downloads: String get() = feed.downloads
    val playlists: String get() = feed.playlists
    val likedSongs: String get() = feed.likedSongs
    val dislikedSongs: String get() = feed.dislikedSongs
    val dislikedSongsSubtitle: String get() = feed.dislikedSongsSubtitle
    val dislikedSongsEmpty: String get() = feed.dislikedSongsEmpty
    val reorderSongs: String get() = feed.reorderSongs
    val doneReordering: String get() = feed.doneReordering
    val reorderHint: String get() = feed.reorderHint
    val moveUp: String get() = feed.moveUp
    val moveDown: String get() = feed.moveDown
    val albums: String get() = feed.albums
    val artists: String get() = feed.artists
    val songs: String get() = feed.songs
    val samples: String get() = feed.samples
    val videos: String get() = feed.videos
    val signInBannerTitle: String get() = feed.signInBannerTitle
    val signInBannerSubtitle: String get() = feed.signInBannerSubtitle
    val recentSearchesSubtitle: String get() = feed.recentSearchesSubtitle
    val quickControls: String get() = feed.quickControls
    val refreshHomeMixes: String get() = feed.refreshHomeMixes
    val curatedForYou: String get() = feed.curatedForYou
    val discoveryStation: String get() = feed.discoveryStation
    val myStation: String get() = feed.myStation
    val userStationSuffix: (String) -> String get() = feed.userStationSuffix
    val artistMixDefaultTitle: String get() = feed.artistMixDefaultTitle
    val artistMixFeaturing: (String) -> String get() = feed.artistMixFeaturing
    val artistMixDefaultSubtitle: String get() = feed.artistMixDefaultSubtitle
    val newReleaseEyebrow: String get() = feed.newReleaseEyebrow
    val featuredPlaylistEyebrow: String get() = feed.featuredPlaylistEyebrow
    val featuredChartEyebrow: String get() = feed.featuredChartEyebrow
    val updatedPlaylistEyebrow: String get() = feed.updatedPlaylistEyebrow
    val findYourMood: String get() = feed.findYourMood
    val yourPlaylists: String get() = feed.yourPlaylists
    val playlistLabel: String get() = feed.playlistLabel
    val albumLabel: String get() = feed.albumLabel
    val singleLabel: String get() = feed.singleLabel
    val trackLabel: String get() = feed.trackLabel
    val radioMixEyebrow: String get() = feed.radioMixEyebrow
    val featuredMixes: String get() = feed.featuredMixes
    val featuredStation: String get() = feed.featuredStation
    val artistAndTrackStations: String get() = feed.artistAndTrackStations
    val moodAndGenreStations: String get() = feed.moodAndGenreStations
    val artistRadioTitle: (String) -> String get() = feed.artistRadioTitle
    val basedOnTrack: (String) -> String get() = feed.basedOnTrack
    val trendingViralHits: String get() = feed.trendingViralHits
    val recentlyPlayedFallback: String get() = feed.recentlyPlayedFallback
    val allMoodsAndGenres: String get() = feed.allMoodsAndGenres
    val forgottenFavorites: String get() = feed.forgottenFavorites
    val recommendedAlbums: String get() = feed.recommendedAlbums
    val newReleases: String get() = feed.newReleases
    val trending: String get() = feed.trending
    val charts: String get() = feed.charts
    val similarArtists: String get() = feed.similarArtists
    val fromYourLibrary: String get() = feed.fromYourLibrary
    val mixedForYou: String get() = feed.mixedForYou
    val shelfSignatureMixes: String get() = feed.shelfSignatureMixes
    val shelfYourMixes: String get() = feed.shelfYourMixes
    val shelfMoodMixes: String get() = feed.shelfMoodMixes
    val musicVideos: String get() = feed.musicVideos
    val moodRelax: String get() = feed.moodRelax
    val moodWorkout: String get() = feed.moodWorkout
    val moodEnergize: String get() = feed.moodEnergize
    val moodFocus: String get() = feed.moodFocus
    val moodCommute: String get() = feed.moodCommute
    val moodParty: String get() = feed.moodParty
    val moodSleep: String get() = feed.moodSleep
    val moodFeelGood: String get() = feed.moodFeelGood
    val moodRomance: String get() = feed.moodRomance
    val moodSad: String get() = feed.moodSad
    val moodChill: String get() = feed.moodChill
    val moodPodcasts: String get() = feed.moodPodcasts
    val featuredPlaylistsForYou: String get() = feed.featuredPlaylistsForYou
    val fromTheCommunity: String get() = feed.fromTheCommunity
    val singlesAndEps: String get() = feed.singlesAndEps
    val singles: String get() = feed.singles
    val newReleasesForYou: String get() = feed.newReleasesForYou
    val coversAndRemixes: String get() = feed.coversAndRemixes
    val livePerformances: String get() = feed.livePerformances
    val featuredOn: String get() = feed.featuredOn
    val latestRelease: String get() = feed.latestRelease
    val albumsAndSingles: String get() = feed.albumsAndSingles
    val similarToPrefix: (String) -> String get() = feed.similarToPrefix
    val moreFromPrefix: (String) -> String get() = feed.moreFromPrefix
    val becauseYouListenedToPrefix: (String) -> String get() = feed.becauseYouListenedToPrefix
    val recentlyPlayedSubtitle: String get() = feed.recentlyPlayedSubtitle
    val personalizedShelvesCount: (Int) -> String get() = feed.personalizedShelvesCount
    val searchingQueryStatus: (String) -> String get() = feed.searchingQueryStatus
    val noSearchResults: String get() = feed.noSearchResults
    val searchResultsHeader: (String) -> String get() = feed.searchResultsHeader
    val songsFoundCount: (Int) -> String get() = feed.songsFoundCount
    val songsFoundYtmJioCount: (Int) -> String get() = feed.songsFoundYtmJioCount
    val songsFoundJioCount: (Int) -> String get() = feed.songsFoundJioCount
    val searchErrorStatus: (String) -> String get() = feed.searchErrorStatus
    val homeErrorStatus: (String) -> String get() = feed.homeErrorStatus
    val artistErrorStatus: (String) -> String get() = feed.artistErrorStatus
    val collectionErrorStatus: (String) -> String get() = feed.collectionErrorStatus
    val personalizedStationEyebrow: String get() = feed.personalizedStationEyebrow
    val sonataListenerPlaceholder: String get() = feed.sonataListenerPlaceholder
    val yourListeningExperienceEyebrow: String get() = feed.yourListeningExperienceEyebrow
    val memberSinceEyebrow: String get() = feed.memberSinceEyebrow

    val audioPipeline: String get() = player.audioPipeline
    val audioPipelineSubtitle: String get() = player.audioPipelineSubtitle
    val autoplay: String get() = player.autoplay
    val autoplayOn: String get() = player.autoplayOn
    val autoplayOff: String get() = player.autoplayOff
    val repeatOff: String get() = player.repeatOff
    val repeatAll: String get() = player.repeatAll
    val repeatOne: String get() = player.repeatOne
    val loadingYoutubeMusic: String get() = player.loadingYoutubeMusic
    val startingRadio: String get() = player.startingRadio
    val radioUnavailable: String get() = player.radioUnavailable
    val startingPersonalMix: String get() = player.startingPersonalMix
    val startingDiscoveryMix: String get() = player.startingDiscoveryMix
    val sleepTimerPaused: String get() = player.sleepTimerPaused
    val resolving: String get() = player.resolving
    val offlineLabel: String get() = player.offlineLabel
    val liveStream: String get() = player.liveStream
    val noTrackPlaying: String get() = player.noTrackPlaying
    val playingTrackStatus: (String) -> String get() = player.playingTrackStatus
    val playingTrackOfflineStatus: (String) -> String get() = player.playingTrackOfflineStatus
    val resolvingTrackStatus: (String) -> String get() = player.resolvingTrackStatus
    val addedToPlayNextStatus: (Int) -> String get() = player.addedToPlayNextStatus
    val addedToQueueStatus: (Int) -> String get() = player.addedToQueueStatus
    val playingNextStatus: (String) -> String get() = player.playingNextStatus
    val addedTrackToQueueStatus: (String) -> String get() = player.addedTrackToQueueStatus
    val mediaCacheClearedStatus: String get() = player.mediaCacheClearedStatus
    val imageCacheClearedStatus: String get() = player.imageCacheClearedStatus
    val updateCheckFailed: String get() = player.updateCheckFailed
    val offlinePlaybackError: (String) -> String get() = player.offlinePlaybackError
    val lyrics: String get() = player.lyrics
    val queue: String get() = player.queue
    val upNext: String get() = player.upNext
    val loadingLyrics: String get() = player.loadingLyrics
    val noLyricsAvailable: String get() = player.noLyricsAvailable
    val favorite: String get() = player.favorite
    val options: String get() = player.options
    val previous: String get() = player.previous
    val next: String get() = player.next
    val tracksCount: (Int) -> String get() = player.tracksCount
    val savedCount: (Int) -> String get() = player.savedCount
    val wordSynced: String get() = player.wordSynced
    val syncedLabel: String get() = player.syncedLabel
    val unavailableLabel: String get() = player.unavailableLabel
    val lyricsTiming: String get() = player.lyricsTiming
    val syncLyrics: String get() = player.syncLyrics
    val translateLyrics: String get() = player.translateLyrics
    val romanizeLyrics: String get() = player.romanizeLyrics
    val sourceLabel: (String) -> String get() = player.sourceLabel
    val playNext: String get() = player.playNext
    val addToQueue: String get() = player.addToQueue
    val addToPlaylist: String get() = player.addToPlaylist
    val removeFromPlaylist: String get() = player.removeFromPlaylist
    val startRadio: String get() = player.startRadio
    val goToArtist: String get() = player.goToArtist
    val songInfo: String get() = player.songInfo
    val like: String get() = player.like
    val unlike: String get() = player.unlike
    val dislike: String get() = player.dislike
    val undislike: String get() = player.undislike
    val removeDislike: String get() = player.undislike
    val dislikedTrackStatus: (String) -> String get() = player.dislikedTrackStatus
    val removedDislikeTrackStatus: (String) -> String get() = player.removedDislikeTrackStatus
    val downloadNotifChannelName: String get() = player.downloadNotifChannelName
    val downloadNotificationChannelName: String get() = player.downloadNotifChannelName
    val downloadNotifTitle: (Int) -> String get() = player.downloadNotifTitle
    val downloadNotificationTitle: (Int) -> String get() = player.downloadNotifTitle
    val downloadNotifProgress: (Int, Int, Int) -> String get() = player.downloadNotifProgress
    val downloadNotificationProgress: (Int, Int, Int) -> String get() = player.downloadNotifProgress
    val downloadNotifCompleteTitle: String get() = player.downloadNotifCompleteTitle
    val downloadNotificationCompleteTitle: String get() = player.downloadNotifCompleteTitle
    val downloadNotifCompleteBody: (Int) -> String get() = player.downloadNotifCompleteBody
    val downloadNotificationCompleteText: (Int) -> String get() = player.downloadNotifCompleteBody
    val downloadNotifWaitingWifi: String get() = player.downloadNotifWaitingWifi
    val downloadNotifWaitingNetwork: String get() = player.downloadNotifWaitingNetwork
    val playCollection: String get() = player.playCollection
    val shufflePlay: String get() = player.shufflePlay
    val openAlbum: String get() = player.openAlbum
    val openPlaylist: String get() = player.openPlaylist
    val sleepTimer: String get() = player.sleepTimer
    val sleepOff: String get() = player.sleepOff
    val sleepEndOfTrack: String get() = player.sleepEndOfTrack
    val sleepMinutesRemaining: (Int) -> String get() = player.sleepMinutesRemaining
    val audioControls: String get() = player.audioControls
    val playbackSpeed: String get() = player.playbackSpeed
    val skipSilence: String get() = player.skipSilence
    val shareCardTitle: String get() = player.shareCardTitle
    val copyLink: String get() = player.copyLink
    val shareMore: String get() = player.shareMore
    val audioPipelineCodec: String get() = player.audioPipelineCodec
    val audioPipelineBitrate: String get() = player.audioPipelineBitrate
    val audioPipelineSampleRate: String get() = player.audioPipelineSampleRate
    val audioPipelineOutput: String get() = player.audioPipelineOutput
    val audioPipelineSource: String get() = player.audioPipelineSource
    val audioPipelineBitTransparent: String get() = player.audioPipelineBitTransparent
    val wifiOnlyDownloadBlocked: String get() = player.wifiOnlyDownloadBlocked
    val alreadyDownloadedNamed: (String) -> String get() = player.alreadyDownloadedNamed
    val alreadyDownloadedShort: String get() = player.alreadyDownloadedShort
    val downloadingNamed: (String) -> String get() = player.downloadingNamed
    val downloadFailedStreamUnavailable: String get() = player.downloadFailedStreamUnavailable
    val extensionVerificationTitle: String get() = player.extensionVerificationTitle
    val extensionOpenBrowser: String get() = player.extensionOpenBrowser
    val extensionUseInApp: String get() = player.extensionUseInApp
    val extensionVerificationDescription: String get() = player.extensionVerificationDescription
    val extensionGrantPlaceholder: String get() = player.extensionGrantPlaceholder
    val extensionApplyGrant: String get() = player.extensionApplyGrant
    val extensionSessionVerified: String get() = player.extensionSessionVerified
    val extensionVerificationFailed: String get() = player.extensionVerificationFailed
    val extensionVerifyAction: String get() = player.extensionVerifyAction
    val extensionVerifyBannerSubtitle: String get() = player.extensionVerifyBannerSubtitle

    val downloadFailedShort: String get() = player.downloadFailedShort
    val downloadFailedNamed: (String) -> String get() = player.downloadFailedNamed
    val downloadedNamed: (String) -> String get() = player.downloadedNamed
    val allTracksAlreadyDownloaded: (Int) -> String get() = player.allTracksAlreadyDownloaded
    val allTracksAlreadyDownloadedShort: String get() = player.allTracksAlreadyDownloadedShort
    val downloadingTracksCount: (Int) -> String get() = player.downloadingTracksCount
    val downloadsClearedStatus: String get() = player.downloadsClearedStatus
    val removedFromCacheStatus: String get() = player.removedFromCacheStatus
    val signingInYtmStatus: String get() = player.signingInYtmStatus
    val signedInAsStatus: (String) -> String get() = player.signedInAsStatus
    val signedInYtmStatus: String get() = player.signedInYtmStatus
    val ytmSessionMissing: String get() = player.ytmSessionMissing
    val ytmConfirmLogin: String get() = player.ytmConfirmLogin
    val ytmSaveFailed: String get() = player.ytmSaveFailed
    val ytmSignOutFailed: String get() = player.ytmSignOutFailed
    val signedOutStatus: String get() = player.signedOutStatus
    val engineInitErrorStatus: (String) -> String get() = player.engineInitErrorStatus
    val recoveringStreamStatus: String get() = player.recoveringStreamStatus
    val playbackStoppedStatus: (String) -> String get() = player.playbackStoppedStatus
    val playbackErrorStatus: (String) -> String get() = player.playbackErrorStatus
    val playFailedStatus: (String) -> String get() = player.playFailedStatus
    val streamBadgeError: String get() = player.streamBadgeError
    val updateOpeningInstaller: String get() = player.updateOpeningInstaller
    val updatePermissionRequired: String get() = player.updatePermissionRequired
    val updateNoApkAsset: String get() = player.updateNoApkAsset
    val updateStartingDownload: String get() = player.updateStartingDownload
    val updateInstallingVersion: (String) -> String get() = player.updateInstallingVersion
    val updateApkMissingRetry: String get() = player.updateApkMissingRetry
    val musicMode: String get() = player.musicMode
    val videoMode: String get() = player.videoMode
    val videoQualityWarningTitle: String get() = player.videoQualityWarningTitle
    val videoQualityWarningBody: String get() = player.videoQualityWarningBody
    val doNotShowAgain: String get() = player.doNotShowAgain
    val switchToVideo: String get() = player.switchToVideo
    val videoQuality: String get() = player.videoQuality
    val videoQualityAuto: String get() = player.videoQualityAuto
    val fullscreen: String get() = player.fullscreen
    val exitFullscreen: String get() = player.exitFullscreen
    val loadingVideo: String get() = player.loadingVideo
    val videoUnavailableStatus: String get() = player.videoUnavailableStatus
    val upgradingQuality: String get() = player.upgradingQuality
    val losslessLabel: String get() = player.losslessLabel
    val cachedLabel: String get() = player.cachedLabel
    val pipelineSourceOfflineDownload: String get() = player.pipelineSourceOfflineDownload
    val pipelineSourceLocalMusic: String get() = player.pipelineSourceLocalMusic
    val pipelineSourceAudioStream: String get() = player.pipelineSourceAudioStream
    val pipelineSourceIdle: String get() = player.pipelineSourceIdle
    val pipelineDspActive: String get() = player.pipelineDspActive
    val pipelineEqualizer: String get() = player.pipelineEqualizer
    val pipelineLoudnessNorm: String get() = player.pipelineLoudnessNorm
    val pipelineNormOff: String get() = player.pipelineNormOff
    val pipelineNormReplayGainTrack: String get() = player.pipelineNormReplayGainTrack
    val pipelineNormReplayGainAlbum: String get() = player.pipelineNormReplayGainAlbum
    val pipelineNormDynamic: String get() = player.pipelineNormDynamic
    val jioSaavnStreamUnavailable: String get() = player.jioSaavnStreamUnavailable
    val downloadStageStarting: String get() = player.downloadStageStarting
    val downloadStageDownloading: String get() = player.downloadStageDownloading
    val downloadStageDownloadingVideo: String get() = player.downloadStageDownloadingVideo
    val downloadStageSaving: String get() = player.downloadStageSaving
    val mixingLabel: String get() = player.mixingLabel
    val mixingLoopBars: (Int) -> String get() = player.mixingLoopBars
    val mixingBpmGlide: (Int, Int) -> String get() = player.mixingBpmGlide
    val mixingBeatSync: String get() = player.mixingBeatSync

    val settingsTitle: String get() = settings.settingsTitle
    val settingsSubtitle: String get() = settings.settingsSubtitle
    val searchSettingsPlaceholder: String get() = settings.searchSettingsPlaceholder
    val searchNoMatch: (String) -> String get() = settings.searchNoMatch
    val sectionAudioQuality: String get() = settings.sectionAudioQuality
    val sectionTheme: String get() = settings.sectionTheme
    val sectionLanguage: String get() = settings.sectionLanguage
    val sectionGlassMotion: String get() = settings.sectionGlassMotion
    val sectionPlayerCovers: String get() = settings.sectionPlayerCovers
    val catPlayback: String get() = settings.catPlayback
    val streamingQuality: String get() = settings.streamingQuality
    val downloadQuality: String get() = settings.downloadQuality
    val designTheme: String get() = settings.designTheme
    val colorAppearance: String get() = settings.colorAppearance
    val themeBasicName: String get() = themes.themeBasicName
    val themeCrimsonShort: String get() = themes.themeCrimsonShort
    val themeCrimsonDesc: String get() = themes.themeCrimsonDesc
    val themeMaterial3Short: String get() = themes.themeMaterial3Short
    val themeMaterial3Desc: String get() = themes.themeMaterial3Desc
    val materialDynamicColor: String get() = themes.materialDynamicColor
    val materialDynamicColorDesc: String get() = themes.materialDynamicColorDesc
    val greetingMorning: String get() = themes.greetingMorning
    val greetingAfternoon: String get() = themes.greetingAfternoon
    val greetingEvening: String get() = themes.greetingEvening
    val exploreSegmentExplore: String get() = themes.exploreSegmentExplore
    val exploreSegmentRadio: String get() = themes.exploreSegmentRadio
    val featuredLabel: String get() = themes.featuredLabel
    val appLanguage: String get() = settings.appLanguage
    val appLanguageDesc: String get() = settings.appLanguageDesc
    val langSystem: String get() = settings.langSystem
    val langEnglish: String get() = settings.langEnglish
    val langTurkish: String get() = settings.langTurkish
    val langRussian: String get() = settings.langRussian
    val langSystemDesc: String get() = settings.langSystemDesc
    val langEnglishDesc: String get() = settings.langEnglishDesc
    val langTurkishDesc: String get() = settings.langTurkishDesc
    val langRussianDesc: String get() = settings.langRussianDesc
    val themeModeSystem: String get() = settings.themeModeSystem
    val themeModeLight: String get() = settings.themeModeLight
    val themeModeDark: String get() = settings.themeModeDark
    val liquidGlass: String get() = settings.liquidGlass
    val liquidGlassDesc: String get() = settings.liquidGlassDesc
    val liquidGlassApiHint: String get() = settings.liquidGlassApiHint
    val glassPerformanceMode: String get() = settings.glassPerformanceMode
    val glassPerformanceDesc: String get() = settings.glassPerformanceDesc
    val reduceDynamicBlur: String get() = settings.reduceDynamicBlur
    val reduceDynamicBlurDesc: String get() = settings.reduceDynamicBlurDesc
    val reduceAnimation: String get() = settings.reduceAnimation
    val reduceAnimationDesc: String get() = settings.reduceAnimationDesc
    val fullScreenCoverArt: String get() = settings.fullScreenCoverArt
    val fullScreenCoverArtDesc: String get() = settings.fullScreenCoverArtDesc
    val animatedArtwork: String get() = settings.animatedArtwork
    val animatedArtworkDesc: String get() = settings.animatedArtworkDesc
    val animatedArtworkCellular: String get() = settings.animatedArtworkCellular
    val animatedArtworkCellularDesc: String get() = settings.animatedArtworkCellularDesc
    val artworkTintedPages: String get() = settings.artworkTintedPages
    val fullScreenDetailCover: String get() = settings.fullScreenDetailCover
    val fullScreenDetailCoverDesc: String get() = settings.fullScreenDetailCoverDesc
    val showTotalDuration: String get() = settings.showTotalDuration
    val showTotalDurationDesc: String get() = settings.showTotalDurationDesc
    val playerBackdrop: String get() = settings.playerBackdrop
    val hdrQualitySources: String get() = settings.hdrQualitySources
    val footerQualitySources: String get() = settings.footerQualitySources
    val includeJioSaavnDownloads: String get() = settings.includeJioSaavnDownloads
    val includeJioSaavnDownloadsDesc: String get() = settings.includeJioSaavnDownloadsDesc
    val includeExtensionsDownloads: String get() = settings.includeExtensionsDownloads
    val includeExtensionsDownloadsDesc: String get() = settings.includeExtensionsDownloadsDesc
    val autoDownloadPlayedFlac: String get() = settings.autoDownloadPlayedFlac
    val autoDownloadPlayedFlacDesc: String get() = settings.autoDownloadPlayedFlacDesc
    val autoUpgradeDownloadsToFlac: String get() = settings.autoUpgradeDownloadsToFlac
    val autoUpgradeDownloadsToFlacDesc: String get() = settings.autoUpgradeDownloadsToFlacDesc
    val hdrStreamingAccounts: String get() = settings.hdrStreamingAccounts
    val providerActiveTag: String get() = settings.providerActiveTag
    val providerUseAction: String get() = settings.providerUseAction
    val hdrAnonymousUsageStats: String get() = settings.hdrAnonymousUsageStats
    val anonymousUsageStatsTitle: String get() = settings.anonymousUsageStatsTitle
    val anonymousUsageStatsDesc: String get() = settings.anonymousUsageStatsDesc
    val anonymousUsageStatsFooter: String get() = settings.anonymousUsageStatsFooter
    val wifiOnlyDownloads: String get() = settings.wifiOnlyDownloads
    val wifiOnlyDownloadsDesc: String get() = settings.wifiOnlyDownloadsDesc
    val autoDownloadLiked: String get() = settings.autoDownloadLiked
    val autoDownloadLikedDesc: String get() = settings.autoDownloadLikedDesc
    val updateDownloadsFlac: String get() = settings.updateDownloadsFlac
    val updateDownloadsFlacDesc: String get() = settings.updateDownloadsFlacDesc
    fun updateDownloadsScanning(count: Int): String = settings.updateDownloadsScanning(count)
    fun updateDownloadsProgress(checked: Int, total: Int, upgraded: Int): String = settings.updateDownloadsProgress(checked, total, upgraded)
    fun updateDownloadsUpgraded(count: Int): String = settings.updateDownloadsUpgraded(count)
    fun updateDownloadsNoFlacFound(count: Int): String = settings.updateDownloadsNoFlacFound(count)
    val updateDownloadsAlreadyFlac: String get() = settings.updateDownloadsAlreadyFlac
    val hdrSmartOfflineSync: String get() = smartSync.hdrSmartOfflineSync
    val footerSmartOfflineSync: String get() = smartSync.footerSmartOfflineSync
    val smartOfflineSync: String get() = smartSync.smartOfflineSync
    val smartOfflineSyncDesc: String get() = smartSync.smartOfflineSyncDesc
    val smartSyncPinnedPlaylists: String get() = smartSync.smartSyncPinnedPlaylists
    val smartSyncPinnedPlaylistsDesc: String get() = smartSync.smartSyncPinnedPlaylistsDesc
    val smartSyncLikedSongs: String get() = smartSync.smartSyncLikedSongs
    val smartSyncLikedSongsDesc: String get() = smartSync.smartSyncLikedSongsDesc
    val smartSyncWifiOnly: String get() = smartSync.smartSyncWifiOnly
    val smartSyncWifiOnlyDesc: String get() = smartSync.smartSyncWifiOnlyDesc
    val smartSyncPersonalMixes: String get() = smartSync.smartSyncPersonalMixes
    val smartSyncPersonalMixesDesc: String get() = smartSync.smartSyncPersonalMixesDesc
    val smartSyncRequireCharging: String get() = smartSync.smartSyncRequireCharging
    val smartSyncRequireChargingDesc: String get() = smartSync.smartSyncRequireChargingDesc
    val backgroundChargingAnalysis: String get() = smartSync.backgroundChargingAnalysis
    val backgroundChargingAnalysisDesc: String get() = smartSync.backgroundChargingAnalysisDesc
    val smartSyncStorageLimit: String get() = smartSync.smartSyncStorageLimit
    val smartSyncIntervalLabel: String get() = smartSync.smartSyncIntervalLabel
    fun smartSyncIntervalHoursChip(hours: Int): String = smartSync.smartSyncIntervalHoursChip(hours)
    fun smartSyncStorageUsage(used: String, limitGb: Int): String = smartSync.smartSyncStorageUsage(used, limitGb)
    val smartSyncNow: String get() = smartSync.smartSyncNow
    val smartSyncCancel: String get() = smartSync.smartSyncCancel
    fun smartSyncRunning(done: Int, total: Int): String = smartSync.smartSyncRunning(done, total)
    val smartSyncUpToDate: String get() = smartSync.smartSyncUpToDate
    val smartSyncPausedWifi: String get() = smartSync.smartSyncPausedWifi
    fun smartSyncLimitReached(limitGb: Int): String = smartSync.smartSyncLimitReached(limitGb)
    val smartSyncNoSources: String get() = smartSync.smartSyncNoSources
    val smartSyncFailed: String get() = smartSync.smartSyncFailed
    fun smartSyncCompleted(count: Int): String = smartSync.smartSyncCompleted(count)
    val hdrVideoDownloads: String get() = settings.hdrVideoDownloads
    val footerVideoDownloads: String get() = settings.footerVideoDownloads
    val downloadVideosIfAvailable: String get() = settings.downloadVideosIfAvailable
    val downloadVideosIfAvailableDesc: String get() = settings.downloadVideosIfAvailableDesc
    val videoDownloadQuality: String get() = settings.videoDownloadQuality
    val videoDl1080Title: String get() = settings.videoDl1080Title
    val videoDl1080Desc: String get() = settings.videoDl1080Desc
    val videoDl1080Size: String get() = settings.videoDl1080Size
    val videoDl720Title: String get() = settings.videoDl720Title
    val videoDl720Desc: String get() = settings.videoDl720Desc
    val videoDl720Size: String get() = settings.videoDl720Size
    val videoDl480Title: String get() = settings.videoDl480Title
    val videoDl480Desc: String get() = settings.videoDl480Desc
    val videoDl480Size: String get() = settings.videoDl480Size
    val videoDl360Title: String get() = settings.videoDl360Title
    val videoDl360Desc: String get() = settings.videoDl360Desc
    val videoDl360Size: String get() = settings.videoDl360Size
    val downloadingVideoStatus: String get() = settings.downloadingVideoStatus
    val hdrStorageLocation: String get() = settings.hdrStorageLocation
    val footerStorageLocation: String get() = settings.footerStorageLocation
    val downloadLocation: String get() = settings.downloadLocation
    val storageLocationInternal: String get() = settings.storageLocationInternal
    val storageLocationExternal: String get() = settings.storageLocationExternal
    val storageInternalDesc: String get() = settings.storageInternalDesc
    val storageExternalDesc: String get() = settings.storageExternalDesc
    val storageInternalLabel: String get() = settings.storageInternalLabel
    val storageExternalLabel: String get() = settings.storageExternalLabel
    val downloadedStorage: String get() = settings.downloadedStorage
    val removeAllDownloadsConfirmTitle: String get() = settings.removeAllDownloadsConfirmTitle
    val removeAllDownloadsConfirmBody: (Int, String) -> String get() = settings.removeAllDownloadsConfirmBody
    val deleteAllOfflineSongs: (Int) -> String get() = settings.deleteAllOfflineSongs
    val hdrQueueTransitions: String get() = settings.hdrQueueTransitions
    val autoplayDesc: String get() = settings.autoplayDesc
    val crossfade: String get() = settings.crossfade
    val automixTitle: String get() = settings.automixTitle
    val automixDesc: String get() = settings.automixDesc
    val aiModelsHeader: String get() = settings.aiModelsHeader
    val aiModelsFooter: String get() = settings.aiModelsFooter
    val aiModelsStatusVerified: String get() = settings.aiModelsStatusVerified
    val aiModelsStatusInstalled: String get() = settings.aiModelsStatusInstalled
    val aiModelsStatusNotInstalled: String get() = settings.aiModelsStatusNotInstalled
    val aiModelsRevisionPrefix: String get() = settings.aiModelsRevisionPrefix
    val aiModelsDownload: String get() = settings.aiModelsDownload
    val aiModelsCheckUpdates: String get() = settings.aiModelsCheckUpdates
    val aiModelsChecking: String get() = settings.aiModelsChecking
    val aiModelsAutoUpdateTitle: String get() = settings.aiModelsAutoUpdateTitle
    val aiModelsAutoUpdateDesc: String get() = settings.aiModelsAutoUpdateDesc
    val aiModelsAnalyzedCount: (Long) -> String get() = settings.aiModelsAnalyzedCount
    val aiModelsDiscoveryCount: (Long) -> String get() = settings.aiModelsDiscoveryCount
    val aiModelsClapTitle: String get() = settings.aiModelsClapTitle
    val aiModelsClapDesc: String get() = settings.aiModelsClapDesc
    val aiModelsClapBadge: String get() = settings.aiModelsClapBadge
    val aiModelsBeatThisTitle: String get() = settings.aiModelsBeatThisTitle
    val aiModelsBeatThisDesc: String get() = settings.aiModelsBeatThisDesc
    val aiModelsBeatThisBadge: String get() = settings.aiModelsBeatThisBadge
    val aiModelsSileroTitle: String get() = settings.aiModelsSileroTitle
    val aiModelsSileroDesc: String get() = settings.aiModelsSileroDesc
    val aiModelsSileroBadge: String get() = settings.aiModelsSileroBadge
    val mixingBeatThisBadge: String get() = settings.mixingBeatThisBadge
    val skipSilenceDesc: String get() = settings.skipSilenceDesc
    val sleepTimerFadeOut: String get() = settings.sleepTimerFadeOut
    val sleepTimerFadeOutDesc: String get() = settings.sleepTimerFadeOutDesc
    val hdrSpeedAndTiming: String get() = settings.hdrSpeedAndTiming
    val hdrHomeFeed: String get() = settings.hdrHomeFeed
    val footerHomeFeed: String get() = settings.footerHomeFeed
    val hideRecents: String get() = settings.hideRecents
    val hideRecentsDesc: String get() = settings.hideRecentsDesc
    val hideTopPicks: String get() = settings.hideTopPicks
    val hideTopPicksDesc: String get() = settings.hideTopPicksDesc
    val hideHomeMoods: String get() = settings.hideHomeMoods
    val hideHomeMoodsDesc: String get() = settings.hideHomeMoodsDesc
    val hideHomeVideos: String get() = settings.hideHomeVideos
    val hideHomeVideosDesc: String get() = settings.hideHomeVideosDesc
    val squareVideoThumbnails: String get() = settings.squareVideoThumbnails
    val squareVideoThumbnailsDesc: String get() = settings.squareVideoThumbnailsDesc
    val hideLyricsPreview: String get() = settings.hideLyricsPreview
    val hideLyricsPreviewDesc: String get() = settings.hideLyricsPreviewDesc
    val blurUnfocusedLyrics: String get() = settings.blurUnfocusedLyrics
    val blurUnfocusedLyricsDesc: String get() = settings.blurUnfocusedLyricsDesc
    val wordByWordSync: String get() = settings.wordByWordSync
    val wordByWordSyncDesc: String get() = settings.wordByWordSyncDesc
    val translateLyricsDesc: String get() = settings.translateLyricsDesc
    val translationLanguage: String get() = settings.translationLanguage
    val romanizeLyricsDesc: String get() = settings.romanizeLyricsDesc
    val globalLyricOffset: String get() = settings.globalLyricOffset
    val footerAppearanceTheme: String get() = settings.footerAppearanceTheme
    val hdrDisplayRendering: String get() = settings.hdrDisplayRendering
    val footerDisplayRendering: String get() = settings.footerDisplayRendering
    val refreshRateHigh: String get() = settings.refreshRateHigh
    val refreshRateDesc: String get() = settings.refreshRateDesc
    val hdrStorageCache: String get() = settings.hdrStorageCache
    val downloadedSongs: String get() = settings.downloadedSongs
    val clearAudioCache: String get() = settings.clearAudioCache
    val clearAudioCacheDesc: String get() = settings.clearAudioCacheDesc
    val pageCacheLabel: String get() = settings.pageCacheLabel
    val cacheLimitLabel: String get() = settings.cacheLimitLabel
    val cacheBreakdownAudio: String get() = settings.cacheBreakdownAudio
    val cacheBreakdownArtwork: String get() = settings.cacheBreakdownArtwork
    val cacheBreakdownCanvas: String get() = settings.cacheBreakdownCanvas
    val cacheBreakdownTotal: String get() = settings.cacheBreakdownTotal
    val editLocalMetadata: String get() = settings.editLocalMetadata
    val metadataTitle: String get() = settings.metadataTitle
    val metadataArtist: String get() = settings.metadataArtist
    val metadataAlbum: String get() = settings.metadataAlbum
    val metadataAlbumArtist: String get() = settings.metadataAlbumArtist
    val metadataYear: String get() = settings.metadataYear
    val metadataGenre: String get() = settings.metadataGenre
    val metadataTrackNumber: String get() = settings.metadataTrackNumber
    val metadataComment: String get() = settings.metadataComment
    val metadataChooseCover: String get() = settings.metadataChooseCover
    val metadataRemoveCover: String get() = settings.metadataRemoveCover
    val metadataSaveSuccess: String get() = settings.metadataSaveSuccess
    val metadataSaveFailed: String get() = settings.metadataSaveFailed
    val metadataReadFailed: String get() = settings.metadataReadFailed
    val clearImageCache: String get() = settings.clearImageCache
    val clearImageCacheDesc: String get() = settings.clearImageCacheDesc
    val hdrPlayerSystem: String get() = settings.hdrPlayerSystem
    val hideStatusBarPlayer: String get() = settings.hideStatusBarPlayer
    val hideStatusBarPlayerDesc: String get() = settings.hideStatusBarPlayerDesc
    val hideQualityBadge: String get() = settings.hideQualityBadge
    val hideQualityBadgeDesc: String get() = settings.hideQualityBadgeDesc
    val stopMusicOnClose: String get() = settings.stopMusicOnClose
    val stopMusicOnCloseDesc: String get() = settings.stopMusicOnCloseDesc
    val showNerdStats: String get() = settings.showNerdStats
    val showNerdStatsDesc: String get() = settings.showNerdStatsDesc
    val hdrYtmAccount: String get() = settings.hdrYtmAccount
    val connectedStatus: String get() = settings.connectedStatus
    val ytmSessionActive: String get() = settings.ytmSessionActive
    val signInYtmSettingsSubtitle: String get() = settings.signInYtmSettingsSubtitle
    val signOutDesc: String get() = settings.signOutDesc
    val signInYtmTitle: String get() = settings.signInYtmTitle
    val signInYtmDesc: String get() = settings.signInYtmDesc
    val hdrAboutUpdates: String get() = settings.hdrAboutUpdates
    val sonataVersion: String get() = settings.sonataVersion
    val downloadUpdateVersion: (String) -> String get() = settings.downloadUpdateVersion
    val openReleaseApk: String get() = settings.openReleaseApk
    val checkForUpdates: String get() = settings.checkForUpdates
    val checkingForUpdates: String get() = settings.checkingForUpdates
    val compareGithubReleases: String get() = settings.compareGithubReleases
    val footerStreamingQuality: String get() = settings.footerStreamingQuality
    val hdrOrderedHighestToSmallest: String get() = settings.hdrOrderedHighestToSmallest
    val footerDownloadQuality: String get() = settings.footerDownloadQuality
    val qualityLossless: String get() = settings.qualityLossless
    val qualityHigh: String get() = settings.qualityHigh
    val qualityMedium: String get() = settings.qualityMedium
    val qualityLow: String get() = settings.qualityLow
    val qualityLosslessDetail: String get() = settings.qualityLosslessDetail
    val qualityHighDetail: String get() = settings.qualityHighDetail
    val qualityMediumDetail: String get() = settings.qualityMediumDetail
    val qualityLowDetail: String get() = settings.qualityLowDetail
    val qualityLosslessDesc: String get() = settings.qualityLosslessDesc
    val qualityHighDesc: String get() = settings.qualityHighDesc
    val qualityMediumDesc: String get() = settings.qualityMediumDesc
    val qualityLowDesc: String get() = settings.qualityLowDesc
    val dlHighest: String get() = settings.dlHighest
    val dlHigh: String get() = settings.dlHigh
    val dlStandard: String get() = settings.dlStandard
    val dlLow: String get() = settings.dlLow
    val themeBasicDesc: String get() = settings.themeBasicDesc
    val backdropMesh: String get() = settings.backdropMesh
    val backdropWaves: String get() = settings.backdropWaves
    val backdropBlurred: String get() = settings.backdropBlurred
    val backdropMeshDesc: String get() = settings.backdropMeshDesc
    val backdropWavesDesc: String get() = settings.backdropWavesDesc
    val backdropBlurredDesc: String get() = settings.backdropBlurredDesc
    val loudnessNormalization: String get() = settings.loudnessNormalization
    val loudnessNormalizationDesc: String get() = settings.loudnessNormalizationDesc
    val normModeOff: String get() = settings.normModeOff
    val normModeOffDesc: String get() = settings.normModeOffDesc
    val normModeReplayGainTrack: String get() = settings.normModeReplayGainTrack
    val normModeReplayGainTrackDesc: String get() = settings.normModeReplayGainTrackDesc
    val normModeReplayGainAlbum: String get() = settings.normModeReplayGainAlbum
    val normModeReplayGainAlbumDesc: String get() = settings.normModeReplayGainAlbumDesc
    val normModeDynamic: String get() = settings.normModeDynamic
    val normModeDynamicDesc: String get() = settings.normModeDynamicDesc
    val equalizerTitle: String get() = settings.equalizerTitle
    val eqPresetFlat: String get() = settings.eqPresetFlat
    val eqPresetHarman: String get() = settings.eqPresetHarman
    val eqPresetBassBoost: String get() = settings.eqPresetBassBoost
    val eqPresetDeepSub: String get() = settings.eqPresetDeepSub
    val eqPresetVocal: String get() = settings.eqPresetVocal
    val eqPresetAcoustic: String get() = settings.eqPresetAcoustic
    val eqPresetElectronic: String get() = settings.eqPresetElectronic
    val eqPresetRock: String get() = settings.eqPresetRock
    val eqPresetClassical: String get() = settings.eqPresetClassical
    val eqPresetLateNight: String get() = settings.eqPresetLateNight
    val eqPresetTrebleSparkle: String get() = settings.eqPresetTrebleSparkle
    val eqPresetPodcast: String get() = settings.eqPresetPodcast
    val eqPresetCustom: String get() = settings.eqPresetCustom
    val eqCustomPresets: String get() = eq.eqCustomPresets
    val eqSavePreset: String get() = eq.eqSavePreset
    val eqSavePresetTitle: String get() = eq.eqSavePresetTitle
    val eqPresetNamePlaceholder: String get() = eq.eqPresetNamePlaceholder
    val eqPresetNameHint: String get() = eq.eqPresetNameHint
    val eqPresetNameReservedError: String get() = eq.eqPresetNameReservedError
    val eqPresetNameTooLongError: String get() = eq.eqPresetNameTooLongError
    val eqDeletePreset: String get() = eq.eqDeletePreset
    val eqAutoPerDevice: String get() = eq.eqAutoPerDevice
    val eqAutoPerDeviceDesc: String get() = eq.eqAutoPerDeviceDesc
    val eqActiveOutputDevice: String get() = eq.eqActiveOutputDevice
    val eqDeviceBindingAction: String get() = eq.eqDeviceBindingAction
    val eqDeviceNoPreset: String get() = eq.eqDeviceNoPreset
    val eqSavedDeviceBindings: String get() = eq.eqSavedDeviceBindings
    val eqUnbindDevice: String get() = eq.eqUnbindDevice
    val eqDeviceKindBluetooth: String get() = eq.eqDeviceKindBluetooth
    val eqDeviceKindUsb: String get() = eq.eqDeviceKindUsb
    val eqDeviceKindWired: String get() = eq.eqDeviceKindWired
    val eqDeviceKindSpeaker: String get() = eq.eqDeviceKindSpeaker
    val eqDeviceKindOther: String get() = eq.eqDeviceKindOther
    val eqDeviceLabelBluetoothAudio: String get() = eq.eqDeviceLabelBluetoothAudio
    val eqDeviceLabelUsbAudio: String get() = eq.eqDeviceLabelUsbAudio
    val eqDeviceLabelWiredHeadphones: String get() = eq.eqDeviceLabelWiredHeadphones
    val eqStudioTitle: String get() = eq.eqStudioTitle
    val eqOpenStudio: String get() = eq.eqOpenStudio
    val eqTabGraphic: String get() = eq.eqTabGraphic
    val eqTabParametric: String get() = eq.eqTabParametric
    val eqTabToneStage: String get() = eq.eqTabToneStage
    val eqBypassAb: String get() = eq.eqBypassAb
    val eqBypassed: String get() = eq.eqBypassed
    val eqActive: String get() = eq.eqActive
    val eqPreamp: String get() = eq.eqPreamp
    val eqAutoHeadroom: String get() = eq.eqAutoHeadroom
    val eqSoftLimiter: String get() = eq.eqSoftLimiter
    val eqReset: String get() = eq.eqReset
    val eqImportAutoEq: String get() = eq.eqImportAutoEq
    val eqImportAutoEqSuccess: String get() = eq.eqImportAutoEqSuccess
    val eqImportAutoEqError: String get() = eq.eqImportAutoEqError
    val eqFilterType: String get() = eq.eqFilterType
    val eqFilterPeaking: String get() = eq.eqFilterPeaking
    val eqFilterLowShelf: String get() = eq.eqFilterLowShelf
    val eqFilterHighShelf: String get() = eq.eqFilterHighShelf
    val eqFilterLowPass: String get() = eq.eqFilterLowPass
    val eqFilterHighPass: String get() = eq.eqFilterHighPass
    val eqFrequency: String get() = eq.eqFrequency
    val eqGain: String get() = eq.eqGain
    val eqQualityQ: String get() = eq.eqQualityQ
    val eqBandEnabled: String get() = eq.eqBandEnabled
    val eqBassTone: String get() = eq.eqBassTone
    val eqTrebleTone: String get() = eq.eqTrebleTone
    val eqStereoBalance: String get() = eq.eqStereoBalance
    val eqStereoWidth: String get() = eq.eqStereoWidth
    val eqHeadphoneCrossfeed: String get() = eq.eqHeadphoneCrossfeed
    val eqBalanceLeft: String get() = eq.eqBalanceLeft
    val eqBalanceCenter: String get() = eq.eqBalanceCenter
    val eqBalanceRight: String get() = eq.eqBalanceRight
    val storageFreeOf: (String, String) -> String get() = settings.storageFreeOf
    val catDiscord: String get() = discord.catDiscord
    val discordSummary: String get() = discord.discordSummary
    val hdrDiscordAccount: String get() = discord.hdrDiscordAccount
    val hdrDiscordPresence: String get() = discord.hdrDiscordPresence
    val discordSignInTitle: String get() = discord.discordSignInTitle
    val discordSignInSubtitle: String get() = discord.discordSignInSubtitle
    val discordSignInCompleting: String get() = discord.discordSignInCompleting
    val discordSignInVerifying: String get() = discord.discordSignInVerifying
    val discordSignInVerifyFailed: String get() = discord.discordSignInVerifyFailed
    val discordTokenTab: String get() = discord.discordTokenTab
    val discordWebTab: String get() = discord.discordWebTab
    val discordManualTokenTitle: String get() = discord.discordManualTokenTitle
    val discordManualTokenHint: String get() = discord.discordManualTokenHint
    val discordManualTokenLabel: String get() = discord.discordManualTokenLabel
    val discordManualTokenInvalid: String get() = discord.discordManualTokenInvalid
    val discordSignInAction: String get() = discord.discordSignInAction
    val discordSignInActionDesc: String get() = discord.discordSignInActionDesc
    val discordSignOutAction: String get() = discord.discordSignOutAction
    val discordSignOutDesc: String get() = discord.discordSignOutDesc
    val discordConsentTitle: String get() = discord.discordConsentTitle
    val discordConsentBody: String get() = discord.discordConsentBody
    val discordConsentContinue: String get() = discord.discordConsentContinue
    val discordEnableRpc: String get() = discord.discordEnableRpc
    val discordEnableRpcDesc: String get() = discord.discordEnableRpcDesc
    val discordActivityType: String get() = discord.discordActivityType
    val discordActivityListening: String get() = discord.discordActivityListening
    val discordActivityPlaying: String get() = discord.discordActivityPlaying
    val discordActivityWatching: String get() = discord.discordActivityWatching
    val discordActivityCompeting: String get() = discord.discordActivityCompeting
    val discordShowTimestamps: String get() = discord.discordShowTimestamps
    val discordShowTimestampsDesc: String get() = discord.discordShowTimestampsDesc
    val discordShowArtwork: String get() = discord.discordShowArtwork
    val discordShowArtworkDesc: String get() = discord.discordShowArtworkDesc
    val discordShowButtons: String get() = discord.discordShowButtons
    val discordShowButtonsDesc: String get() = discord.discordShowButtonsDesc
    val discordSimpleSummaryTitle: String get() = discord.discordSimpleSummaryTitle
    val discordSimpleSummaryDesc: String get() = discord.discordSimpleSummaryDesc
    val discordStatusLabel: String get() = discord.discordStatusLabel
    val discordStatusConnected: String get() = discord.discordStatusConnected
    val discordStatusConnectedAs: (String) -> String get() = discord.discordStatusConnectedAs
    val discordStatusConnecting: String get() = discord.discordStatusConnecting
    val discordStatusReconnecting: String get() = discord.discordStatusReconnecting
    val discordStatusDisconnected: String get() = discord.discordStatusDisconnected
    val discordStatusAuthFailed: String get() = discord.discordStatusAuthFailed
    val discordStatusConnectionFailed: String get() = discord.discordStatusConnectionFailed
    val discordStatusError: (String) -> String get() = discord.discordStatusError
    val discordReconnect: String get() = discord.discordReconnect
    val discordWebViewRendererGoneTitle: String get() = discord.discordWebViewRendererGoneTitle
    val discordWebViewRendererGoneBody: String get() = discord.discordWebViewRendererGoneBody
    val discordWebViewUnavailableTitle: String get() = discord.discordWebViewUnavailableTitle
    val discordWebViewUnavailableBody: String get() = discord.discordWebViewUnavailableBody
    val discordWebViewLoadErrorTitle: String get() = discord.discordWebViewLoadErrorTitle
    val discordWebViewLoadErrorBody: String get() = discord.discordWebViewLoadErrorBody
    val followedArtistsTitle: String get() = accountArtists.followedArtistsTitle
    val followedArtistsSubtitle: String get() = accountArtists.followedArtistsSubtitle
    val followedArtistsCount: (Int) -> String get() = accountArtists.followedArtistsCount
    val followedArtistsEmptyTitle: String get() = accountArtists.followedArtistsEmptyTitle
    val followedArtistsEmptySubtitle: String get() = accountArtists.followedArtistsEmptySubtitle
    val followedArtistsSignInHint: String get() = accountArtists.followedArtistsSignInHint
    val unfollow: String get() = accountArtists.unfollow
    val followArtistCd: (String) -> String get() = accountArtists.followArtistCd
    val unfollowArtistCd: (String) -> String get() = accountArtists.unfollowArtistCd
    val followedArtistStatus: (String) -> String get() = accountArtists.followedArtistStatus
    val unfollowedArtistStatus: (String) -> String get() = accountArtists.unfollowedArtistStatus
    val artistFollowUpdateFailed: String get() = accountArtists.artistFollowUpdateFailed
    val streamingPlatformsTitle: String get() = accountArtists.streamingPlatformsTitle
    val streamingPlatformsSubtitle: String get() = accountArtists.streamingPlatformsSubtitle
    val providerStatusActive: String get() = accountArtists.providerStatusActive
    val providerStatusSwitch: String get() = accountArtists.providerStatusSwitch
    val providerStatusSignIn: String get() = accountArtists.providerStatusSignIn
    val providerStatusConnected: String get() = accountArtists.providerStatusConnected
    val releasesCount: (Int) -> String get() = accountArtists.releasesCount
    val lyricsProviderAction: String get() = lyricsProvider.lyricsProviderAction
    val lyricsProviderButtonCd: String get() = lyricsProvider.lyricsProviderButtonCd
    val lyricsProviderSheetTitle: String get() = lyricsProvider.lyricsProviderSheetTitle
    val lyricsProviderSheetSubtitle: String get() = lyricsProvider.lyricsProviderSheetSubtitle
    val lyricsProviderLoading: String get() = lyricsProvider.lyricsProviderLoading
    val lyricsProviderFetchingMore: String get() = lyricsProvider.lyricsProviderFetchingMore
    val lyricsSyncWordSynced: String get() = lyricsProvider.lyricsSyncWordSynced
    val lyricsSyncLineSynced: String get() = lyricsProvider.lyricsSyncLineSynced
    val lyricsSyncPlain: String get() = lyricsProvider.lyricsSyncPlain
    val lyricsSyncAuto: String get() = lyricsProvider.lyricsSyncAuto
    val lyricsProviderLineCount: (Int) -> String get() = lyricsProvider.lyricsProviderLineCount
    val lyricsProviderEmpty: String get() = lyricsProvider.lyricsProviderEmpty
    val lyricsProviderNoLyricsFrom: (String) -> String get() = lyricsProvider.lyricsProviderNoLyricsFrom
    val lyricsProviderActive: String get() = lyricsProvider.lyricsProviderActive
    val lyricsProviderSelectedCd: String get() = lyricsProvider.lyricsProviderSelectedCd
    val lyricsProviderPriorityHint: String get() = lyricsProvider.lyricsProviderPriorityHint
    val lyricsProviderMoveUpCd: String get() = lyricsProvider.lyricsProviderMoveUpCd
    val lyricsProviderMoveDownCd: String get() = lyricsProvider.lyricsProviderMoveDownCd
    val lyricsProviderUnavailableShort: String get() = lyricsProvider.lyricsProviderUnavailableShort
    val lyricsProviderResetOrder: String get() = lyricsProvider.lyricsProviderResetOrder
    val extensionTokenAction: String get() = providerAuth.extensionTokenAction
    val providerAuthDeezerSubtitle: String get() = providerAuth.providerAuthDeezerSubtitle
    val providerAuthTidalSubtitle: String get() = providerAuth.providerAuthTidalSubtitle
    val providerAuthYtmSubtitle: String get() = providerAuth.providerAuthYtmSubtitle
    val providerAuthChoosePlatformTitle: String get() = providerAuth.providerAuthChoosePlatformTitle
    val providerAuthChoosePlatformSubtitle: String get() = providerAuth.providerAuthChoosePlatformSubtitle
    val providerAuthSwitchAccount: String get() = providerAuth.providerAuthSwitchAccount
    val providerAuthConnectedBadge: String get() = providerAuth.providerAuthConnectedBadge
    val providerAuthAutoDetected: String get() = providerAuth.providerAuthAutoDetected
    val providerAuthAlreadyLoggedInHint: String get() = providerAuth.providerAuthAlreadyLoggedInHint
    val providerAuthUseCurrentSession: String get() = providerAuth.providerAuthUseCurrentSession
    val providerAuthResetWebSession: String get() = providerAuth.providerAuthResetWebSession
    val providerAuthArlCookie: String get() = providerAuth.providerAuthArlCookie
    val providerAuthWebSignIn: String get() = providerAuth.providerAuthWebSignIn
    val providerAuthArlToken: String get() = providerAuth.providerAuthArlToken
    val providerAuthDeezerArlHint: String get() = providerAuth.providerAuthDeezerArlHint
    val providerAuthDeezerArlLabel: String get() = providerAuth.providerAuthDeezerArlLabel
    val providerAuthQobuzSubtitle: String get() = providerAuth.providerAuthQobuzSubtitle
    val providerAuthWebSso: String get() = providerAuth.providerAuthWebSso
    val providerAuthEmailPassword: String get() = providerAuth.providerAuthEmailPassword
    val providerAuthEmailOrUsername: String get() = providerAuth.providerAuthEmailOrUsername
    val providerAuthPassword: String get() = providerAuth.providerAuthPassword
    val providerAuthQobuzTokenLabel: String get() = providerAuth.providerAuthQobuzTokenLabel
    val providerAuthDeviceCode: String get() = providerAuth.providerAuthDeviceCode
    val providerAuthOpenTidalLink: String get() = providerAuth.providerAuthOpenTidalLink
    val providerAuthWaitingConfirmation: String get() = providerAuth.providerAuthWaitingConfirmation
    val providerAuthStartFailed: (String) -> String get() = providerAuth.providerAuthStartFailed
    val providerAuthFailed: (String) -> String get() = providerAuth.providerAuthFailed
    val providerAuthDeviceStartFailed: (String) -> String get() = providerAuth.providerAuthDeviceStartFailed
    val providerAuthTokenFailed: (String) -> String get() = providerAuth.providerAuthTokenFailed
    val dlLosslessFlac: String get() = providerAuth.dlLosslessFlac
    val dlLosslessFlacDesc: String get() = providerAuth.dlLosslessFlacDesc
    val dlLosslessFlacSize: String get() = providerAuth.dlLosslessFlacSize
    val dlHighestDesc: String get() = providerAuth.dlHighestDesc
    val dlHighestSize: String get() = providerAuth.dlHighestSize
    val dlHighDesc: String get() = providerAuth.dlHighDesc
    val dlHighSize: String get() = providerAuth.dlHighSize
    val dlStandardDesc: String get() = providerAuth.dlStandardDesc
    val dlStandardSize: String get() = providerAuth.dlStandardSize
    val dlLowDesc: String get() = providerAuth.dlLowDesc
    val dlLowSize: String get() = providerAuth.dlLowSize
    val moodFeelingBlue: String get() = providerAuth.moodFeelingBlue
    val moodHeartbreak: String get() = providerAuth.moodHeartbreak
}

val EnglishSonataStrings = SonataStrings(
    common = CommonStrings(
        tabHome = "Home",
        tabExplore = "Explore",
        tabRadio = "Mix",
        tabLibrary = "Library",
        tabSearch = "Search",
        play = "Play",
        pause = "Pause",
        shuffle = "Shuffle",
        radio = "Radio",
        save = "Save",
        saved = "Saved",
        download = "Download",
        downloaded = "Downloaded",
        share = "Share",
        close = "Close",
        cancel = "Cancel",
        back = "Back",
        clear = "Clear",
        done = "Done",
        retry = "Retry",
        refresh = "Refresh",
        seeAll = "See all",
        signIn = "Sign In",
        signOut = "Sign Out",
        account = "Account",
        remove = "Remove",
        create = "Create",
        ok = "OK",
        reset = "Reset",
        off = "Off",
        homeHeading = "Home",
        exploreHeading = "Explore",
        radioHeading = "Mix",
        libraryHeading = "Library",
        searchPlaceholder = "Search songs, artists, albums...",
        notSignedInStatus = "Not Signed In",
        playSongsToBuildHistory = "Songs you play will appear here",
        noDownloadsYet = "No offline downloads yet",
        noDownloadsHint = "Download songs or playlists to listen offline",
        playAll = "Play All",
        downloadAll = "Download All",
        removeDownload = "Remove Download",
        removeAllDownloads = "Remove All Downloads",
        removePlaylistDownloads = "Remove downloaded playlist",
        removedPlaylistDownloads = { n ->
            if (n == 0) "Playlist offline sync disabled" else "Removed playlist download ($n tracks deleted)"
        },
        topSongs = "Top Songs",
        releases = "Releases",
        fansMightLike = "Fans Might Also Like",
        aboutArtist = "About",
        subscribe = "Subscribe",
        subscribed = "Subscribed",
        addedArtistToast = { name -> "Subscribed to $name" },
        removedArtistToast = { name -> "Removed $name" },
        emptyCollection = "No tracks found",
        newPlaylist = "New Playlist",
        createPlaylist = "Create Playlist",
        editPlaylist = "Edit Playlist",
        deletePlaylist = "Delete Playlist",
        deletePlaylistConfirmTitle = "Delete playlist?",
        deletePlaylistConfirmMessage = { name -> "Permanently delete \"$name\" from your account and library?" },
        deleteAction = "Delete",
        playlistDeletedStatus = { name -> "Deleted \"$name\"" },
        failedDeletePlaylist = "Failed to delete playlist",
        playlistName = "Playlist name",
        playlistDescription = "Description (optional)",
        playlistPrivacy = "Privacy",
        privacyKeep = "Keep current",
        privacyPrivate = "Private",
        privacyUnlisted = "Unlisted",
        privacyPublic = "Public",
        changeCover = "Change Cover",
        coverSelected = "New cover selected",
        saving = "Saving...",
        editPlaylistHint = "Changes sync directly to your YouTube Music account.",
        updateAvailable = "Update Available",
        downloadNow = "Download Now",
        installNow = "Install Now",
        later = "Later",
        downloadingApk = "Downloading APK...",
        offlineLibrary = "Offline Library",
        offlinePlaylist = "Offline Playlist",
        artistDefault = "Artist",
        unknownArtist = "Unknown Artist",
        unknownAlbum = "Unknown Album",
        unknownTrack = "Unknown Track",
        badgeLocal = "Local",
        nothingToUpdate = "Nothing to update",
        signInToEditPlaylists = "Sign in to YouTube Music to edit playlists",
        selectAtLeastOnePlaylist = "Select at least one playlist",
        playlistNameEmpty = "Playlist name cannot be empty",
        noProviderMatchFound = "Some tracks are unavailable on the selected music service.",
        failedUpdatePlaylist = "Failed to update playlist",
        failedCreatePlaylist = "Failed to create playlist",
        failedUploadCover = "Failed to upload playlist cover",
        updatedPlaylistAndCover = "Updated playlist & cover",
        updatedPlaylistCover = "Updated playlist cover",
        updatedPlaylist = "Updated playlist",
        addingToPlaylistStatus = "Adding to playlist...",
        creatingPlaylistStatus = { name -> "Creating $name..." },
        createdPlaylistStatus = { name -> "Created \"$name\"" },
        addedSingleTrackToPlaylists = { title, count -> "Added $title to $count playlist(s)" },
        addedTracksToPlaylistsCount = { tracks, playlists -> "Added $tracks tracks to $playlists playlist(s)" },
        addedToSomePlaylists = { ok, total -> "Added to $ok of $total playlists" },
        alreadyInPlaylist = "Already in this playlist",
        alreadyAddedBadge = "Already added",
        couldNotAddToPlaylist = "Could not add to playlist",
        removedFromPlaylistStatus = "Removed from playlist",
        couldNotRemoveFromPlaylist = "Could not remove from playlist",
        noTracksInCollection = { title -> "No tracks found in $title" },
        loadingNamedStatus = { title -> "Loading $title..." },
        openingNamedStatus = { title -> "Opening $title..." },
        tracksInCollectionStatus = { count, title -> "$count tracks in $title" },
        offlineSongsCount = { count -> "$count offline songs" },
        offlinePlaylistSongsCount = { count -> "$count offline playlist songs" },
        downloadedSongsCount = { count -> "$count downloaded songs" },
        pinned = "Pinned",
        pinToLibrary = "Pin",
        unpinFromLibrary = "Unpin",
        addToLibrary = "Add to Library",
        removeFromLibrary = "Remove from Library",
        pinnedStatus = { title -> "Pinned \"$title\"" },
        unpinnedStatus = { title -> "Unpinned \"$title\"" },
        addedToLibraryStatus = { title -> "Added \"$title\" to Library" },
        removedFromLibraryStatus = { title -> "Removed \"$title\" from Library" },
        removeFromLastPlayed = "Remove from Last Played",
        playing = "Playing",
        paused = "Paused",
        trackOptions = "Track options",
        clearSearch = "Clear search",
        selectedTracks = "Selected Tracks",
        saveToPlaylists = "Save to playlists",
        selected = "Selected",
        couldNotReadImage = "Could not read selected image",
        savedImageToGallery = "Saved image to Pictures/Sonata",
        failedToSaveImage = "Failed to save image",
        showLess = "Show less",
        showMore = "More",
        shareArtist = "Share artist",
        playPopularTracks = "Play popular tracks",
        playSample = "Play sample",
        following = "Following",
        follow = "Follow",
        activeDownloadsHeader = { n -> "ACTIVE DOWNLOADS ($n)" },
        cancelDownload = "Cancel download",
        deleteDownload = "Delete download",
        wifiOnlyChip = { on -> if (on) "Wi-Fi: On" else "Wi-Fi: Off" },
        tracksCountWithDuration = { count, mins ->
            val countLabel = if (count == 1) "1 song" else "$count songs"
            if (mins > 0L) "$countLabel, $mins minutes" else countLabel
        },
        shareTrackCountBadge = { count -> "$count ${if (count == 1) "TRACK" else "TRACKS"}" },
        shareEyebrowSong = "SONG",
        shareEyebrowAlbum = "ALBUM",
        shareEyebrowPlaylist = "PLAYLIST",
        shareEyebrowArtist = "ARTIST",
        ytmWebViewRendererGoneTitle = "Sign-in page was stopped by the system",
        ytmWebViewRendererGoneBody = "Tap Retry to reload the sign-in page without losing progress.",
        ytmWebViewUnavailableTitle = "WebView is unavailable on this device",
        ytmWebViewUnavailableBody = "Could not initialize the system WebView provider. Retry or check Android System WebView.",
        updateSignatureMismatch = "Downloaded APK signature does not match installed app",
        quickToggleGlass = "Glass",
        quickToggleMotionArt = "Motion Art",
        quickToggleLight = "Basic Light",
        quickToggleDark = "Basic Dark",
        quickToggleAuto = "Auto",
        translationLangName = { code ->
            when (code.lowercase(Locale.ROOT)) {
                "auto" -> "Auto (App Language)"
                "en" -> "English"
                "tr" -> "Turkish"
                "ru" -> "Russian"
                "es" -> "Spanish"
                "ja" -> "Japanese"
                "ko" -> "Korean"
                "de" -> "German"
                else -> code.uppercase(Locale.ROOT)
            }
        },
        importPlaylist = "Import Playlist (M3U8 / JSON)",
        exportM3u8 = "Export M3U8",
        exportJson = "Export JSON",
        removeDuplicates = "Remove Duplicates",
        playlistExported = { name, format -> "Exported \"$name\" ($format)" },
        playlistExportFailed = { err ->
            if (err.isBlank()) "Failed to export playlist" else "Export failed: $err"
        },
        playlistImported = { name, count ->
            val trackWord = if (count == 1) "track" else "tracks"
            "Imported \"$name\" ($count $trackWord)"
        },
        playlistImportFailed = { err ->
            if (err.isBlank()) "Failed to import playlist" else "Import failed: $err"
        },
        playlistImportTooLarge = "Playlist file exceeds the 16 MiB limit",
        playlistDedupRemoved = { count ->
            if (count == 1) "Removed 1 duplicate track" else "Removed $count duplicate tracks"
        },
        playlistDedupNone = "No duplicate tracks found",
        playlistDedupPersonalOnly = "Duplicate removal is only available for personal playlists",
        importedPlaylistDefaultName = "Imported Playlist",
    ),
    feed = FeedStrings(
        topPicksForYou = "Top Picks for You",
        lastPlayed = "Last Played",
        quickPicks = "Quick picks",
        recentSearches = "Recent searches",
        listeningHistory = "History",
        downloads = "Downloads",
        playlists = "Playlists",
        likedSongs = "Liked Songs",
        dislikedSongs = "Disliked Songs",
        dislikedSongsSubtitle = "Hidden from recommendations",
        dislikedSongsEmpty = "No disliked songs yet",
        reorderSongs = "Reorder Songs",
        doneReordering = "Done",
        reorderHint = "Drag handle or use arrows to reorder",
        moveUp = "Move up",
        moveDown = "Move down",
        albums = "Albums",
        artists = "Artists",
        songs = "Songs",
        samples = "Samples",
        videos = "Videos",
        signInBannerTitle = "Sign in to YouTube Music",
        signInBannerSubtitle = "Sync playlists, likes, and Extreme audio quality",
        recentSearchesSubtitle = "Recent searches",
        quickControls = "Quick Controls",
        refreshHomeMixes = "Refresh Home & Mixes",
        curatedForYou = "CURATED FOR YOU",
        discoveryStation = "Discovery Station",
        myStation = "My Station",
        userStationSuffix = { name -> "$name's Station" },
        artistMixDefaultTitle = "Favorites Mix",
        artistMixFeaturing = { artist -> "Featuring $artist" },
        artistMixDefaultSubtitle = "Personalized artist mix",
        newReleaseEyebrow = "NEW RELEASE",
        featuredPlaylistEyebrow = "FEATURED PLAYLIST",
        featuredChartEyebrow = "FEATURED CHART",
        updatedPlaylistEyebrow = "UPDATED PLAYLIST",
        findYourMood = "Find Your Mood",
        yourPlaylists = "Your Playlists",
        playlistLabel = "Playlist",
        albumLabel = "Album",
        singleLabel = "Single",
        trackLabel = "Track",
        radioMixEyebrow = "RADIO MIX",
        featuredMixes = "Featured Mixes",
        featuredStation = "Featured Station",
        artistAndTrackStations = "Artist & Track Stations",
        moodAndGenreStations = "Mood & Genre Stations",
        artistRadioTitle = { artist -> "$artist Radio" },
        basedOnTrack = { title -> "Based on $title" },
        trendingViralHits = "Trending & Viral Hits",
        recentlyPlayedFallback = "Recently Played",
        allMoodsAndGenres = "Moods & Genres",
        forgottenFavorites = "Forgotten Favorites",
        recommendedAlbums = "Recommended Albums",
        newReleases = "New Releases",
        trending = "Trending",
        charts = "Charts",
        similarArtists = "Similar Artists",
        fromYourLibrary = "From Your Library",
        mixedForYou = "Mixed for You",
        shelfSignatureMixes = "Signature Mixes",
        fanCount = { n -> "$n fans" },
        topArtists = "Top Artists",
        mostPlayedArtists = "Most Played Artists",
        topAlbums = "Top Albums",
        topPlaylists = "Top Playlists",
        mostStreamed = "Most Streamed",
        popular = "Popular",
        yourMix = "Your Mix",
        mixesAndStations = "Mixes & Stations",
        deezerCurated = "Deezer Curated Playlists",
        qobuzCurated = "Qobuz Curated Playlists",
        idealDiscography = "Ideal Discography",
        pressAwards = "Press Awards",
        freshPlaylists = "Fresh Playlists",
        editorsPicks = "Editors’ Picks",
        trendingPlaylists = "Trending Playlists",
        madeForYou = "Made for You",
        featuredAlbums = "Featured Albums",
        genrePlaylists = "Genre Playlists",
        deezerStations = "Deezer Stations",
        moodAndThemeMixes = "Mood & Theme Mixes",
        qobuzEditorialStations = "Qobuz Editorial Stations",
        curatedMixes = "Curated Mixes",
        recommendedForYou = "Recommended for You",
        dailyDiscovery = "Daily Discovery",
        staffPicks = "Staff Picks",
        essentialAlbums = "Essential Albums",
        radioStations = "Radio Stations",
        topWorldwide = "Top Worldwide",
        infinitePersonalizedMix = "Infinite personalized mix",
        deezerMix = "Deezer Mix",
        shelfYourMixes = "Your Mixes",
        shelfMoodMixes = "Mood Mixes",
        musicVideos = "Music Videos",
        moodRelax = "Relax",
        moodWorkout = "Workout",
        moodEnergize = "Energize",
        moodFocus = "Focus",
        moodCommute = "Commute",
        moodParty = "Party",
        moodSleep = "Sleep",
        moodFeelGood = "Feel Good",
        moodRomance = "Romance",
        moodSad = "Sad",
        moodChill = "Chill",
        moodPodcasts = "Podcasts",
        featuredPlaylistsForYou = "Featured playlists for you",
        fromTheCommunity = "From the community",
        singlesAndEps = "Singles & EPs",
        singles = "Singles",
        newReleasesForYou = "New releases for you",
        coversAndRemixes = "Covers & remixes",
        livePerformances = "Live performances",
        featuredOn = "Featured on",
        latestRelease = "Latest Release",
        albumsAndSingles = "Albums & Singles",
        similarToPrefix = { x -> "Similar to $x" },
        moreFromPrefix = { x -> "More from $x" },
        becauseYouListenedToPrefix = { x -> "Because you listened to $x" },
        recentlyPlayedSubtitle = "Recently played",
        personalizedShelvesCount = { n -> "$n personalized shelves" },
        searchingQueryStatus = { q -> "Searching \"$q\"..." },
        noSearchResults = "No results found",
        searchResultsHeader = { q -> "Search: $q" },
        songsFoundCount = { n -> "$n songs found" },
        songsFoundYtmJioCount = { n -> "$n songs found (YTM + JioSaavn)" },
        songsFoundJioCount = { n -> "$n songs found (JioSaavn)" },
        searchErrorStatus = { msg -> "Search error: $msg" },
        homeErrorStatus = { msg -> "Home error: $msg" },
        artistErrorStatus = { msg -> "Artist error: $msg" },
        collectionErrorStatus = { msg -> "Collection error: $msg" },
        personalizedStationEyebrow = "PERSONALIZED STATION",
        sonataListenerPlaceholder = "SONATA LISTENER",
        yourListeningExperienceEyebrow = "YOUR LISTENING EXPERIENCE",
        memberSinceEyebrow = "MEMBER\nSINCE",
    ),
    player = PlayerStrings(
        audioPipeline = "Audio Pipeline",
        audioPipelineSubtitle = "Codec & bit depth",
        autoplay = "Autoplay",
        autoplayOn = "Endless playback enabled",
        autoplayOff = "Endless playback disabled",
        repeatOff = "Repeat off",
        repeatAll = "Repeat playlist",
        repeatOne = "Repeat track",
        loadingYoutubeMusic = "Loading YouTube Music...",
        startingRadio = "Starting endless radio...",
        radioUnavailable = "Could not start radio right now",
        startingPersonalMix = "Starting personal mix...",
        startingDiscoveryMix = "Starting discovery mix...",
        sleepTimerPaused = "Sleep timer paused playback",
        resolving = "Resolving...",
        offlineLabel = "Offline",
        liveStream = "Live Stream",
        noTrackPlaying = "Nothing Playing",
        playingTrackStatus = { title -> "Playing $title" },
        playingTrackOfflineStatus = { title -> "Playing $title (Offline)" },
        resolvingTrackStatus = { title -> "Resolving $title..." },
        addedToPlayNextStatus = { n -> "Added $n tracks to Play Next" },
        addedToQueueStatus = { n -> "Added $n tracks to Queue" },
        playingNextStatus = { title -> "Playing next: $title" },
        addedTrackToQueueStatus = { title -> "Added $title to queue" },
        mediaCacheClearedStatus = "Media & lyrics cache cleared",
        imageCacheClearedStatus = "Image cache cleared",
        updateCheckFailed = "Update check failed",
        offlinePlaybackError = { msg -> "Offline playback error: $msg" },
        lyrics = "Lyrics",
        queue = "Queue",
        upNext = "Up Next",
        loadingLyrics = "Loading lyrics...",
        noLyricsAvailable = "No lyrics available",
        favorite = "Favorite",
        options = "Options",
        previous = "Previous",
        next = "Next",
        tracksCount = { n -> "$n tracks" },
        savedCount = { n -> "$n saved" },
        wordSynced = "Word-Synced",
        syncedLabel = "Synced",
        unavailableLabel = "Unavailable",
        lyricsTiming = "Timing Offset",
        syncLyrics = "Sync",
        translateLyrics = "Translate Lyrics",
        romanizeLyrics = "Romanize Lyrics",
        sourceLabel = { src -> "Source: $src" },
        playNext = "Play Next",
        addToQueue = "Add to Queue",
        addToPlaylist = "Add to Playlist",
        removeFromPlaylist = "Remove from Playlist",
        startRadio = "Start Radio",
        goToArtist = "Go to Artist",
        songInfo = "Song Info",
        like = "Like",
        unlike = "Unlike",
        dislike = "Dislike",
        undislike = "Remove Dislike",
        dislikedTrackStatus = { title -> "Disliked $title" },
        removedDislikeTrackStatus = { title -> "Removed dislike for $title" },
        downloadNotifChannelName = "Offline Downloads",
        downloadNotifTitle = { total ->
            if (total == 1) "Downloading 1 song" else "Downloading $total songs"
        },
        downloadNotifProgress = { completed, total, remaining ->
            "$completed / $total completed · $remaining remaining"
        },
        downloadNotifCompleteTitle = "Downloads complete",
        downloadNotifCompleteBody = { total ->
            if (total == 1) "1 / 1 song downloaded" else "$total / $total songs downloaded"
        },
        downloadNotifWaitingWifi = "Waiting for Wi-Fi…",
        downloadNotifWaitingNetwork = "Waiting for network…",
        playCollection = "Play",
        shufflePlay = "Shuffle",
        openAlbum = "Open Album",
        openPlaylist = "Open Playlist",
        sleepTimer = "Sleep Timer",
        sleepOff = "Off",
        sleepEndOfTrack = "End of Track",
        sleepMinutesRemaining = { m -> "${m}m left" },
        audioControls = "Audio Controls",
        playbackSpeed = "Playback Speed",
        skipSilence = "Skip Silence",
        shareCardTitle = "Share",
        copyLink = "Copy Link",
        shareMore = "More",
        audioPipelineCodec = "Codec",
        audioPipelineBitrate = "Bitrate",
        audioPipelineSampleRate = "Sample Rate",
        audioPipelineOutput = "Output Path",
        audioPipelineSource = "Source",
        audioPipelineBitTransparent = "Bit-transparent output (no resampling/DSP)",
        wifiOnlyDownloadBlocked = "Wi-Fi required for downloads (Wi-Fi only enabled)",
        alreadyDownloadedNamed = { title -> "Already downloaded: $title" },
        alreadyDownloadedShort = "Already downloaded",
        downloadingNamed = { title -> "Downloading $title..." },
        downloadFailedStreamUnavailable = "Download failed: stream unavailable",
        extensionVerificationTitle = "Verify extension",
        extensionOpenBrowser = "Browser",
        extensionUseInApp = "Continue in app",
        extensionVerificationDescription = "Complete verification to restore streaming and downloads",
        extensionGrantPlaceholder = "Paste grant or callback URL",
        extensionApplyGrant = "Apply",
        extensionSessionVerified = "Extension session verified",
        extensionVerificationFailed = "Extension verification failed. Please try again.",
        extensionVerifyAction = "Verify",
        extensionVerifyBannerSubtitle = "Tap to renew lossless session",
        downloadFailedShort = "Download failed",
        downloadFailedNamed = { msg -> "Download failed: $msg" },
        downloadedNamed = { title -> "Downloaded $title" },
        allTracksAlreadyDownloaded = { count -> "All $count tracks already downloaded" },
        allTracksAlreadyDownloadedShort = "All tracks already downloaded",
        downloadingTracksCount = { count -> "Downloading $count tracks..." },
        downloadsClearedStatus = "Downloads cleared",
        removedFromCacheStatus = "Removed from cache",
        signingInYtmStatus = "Signing in to YouTube Music...",
        signedInAsStatus = { name -> "Signed in as $name" },
        signedInYtmStatus = "Signed in to YouTube Music",
        ytmSessionMissing = "Finish signing in to YouTube Music and try again.",
        ytmConfirmLogin = "Tap Sign in to use this account in Sonata.",
        ytmSaveFailed = "Could not save this session. Try again.",
        ytmSignOutFailed = "Could not remove the saved session. Try again.",
        signedOutStatus = "Signed out",
        engineInitErrorStatus = { msg -> "Engine init error: $msg" },
        recoveringStreamStatus = "Recovering stream...",
        playbackStoppedStatus = { msg -> "Playback stopped: $msg" },
        playbackErrorStatus = { msg -> "Playback error: $msg" },
        playFailedStatus = { msg -> "Play failed: $msg" },
        streamBadgeError = "Error",
        updateOpeningInstaller = "Opening installer...",
        updatePermissionRequired = "Allow 'Install unknown apps' for Sonata, then tap Install.",
        updateNoApkAsset = "No APK asset found in this release.",
        updateStartingDownload = "Starting download...",
        updateInstallingVersion = { ver -> "Installing Sonata v$ver..." },
        updateApkMissingRetry = "Downloaded APK missing; please retry.",
        musicMode = "Music",
        videoMode = "Video",
        videoQualityWarningTitle = "Video Mode Audio Quality",
        videoQualityWarningBody = "Switching to Video mode plays the music video's audio stream, which may lower audio quality compared to Music mode.",
        doNotShowAgain = "Do not show again",
        switchToVideo = "Switch to Video",
        videoQuality = "Video Quality",
        videoQualityAuto = "Auto",
        fullscreen = "Fullscreen",
        exitFullscreen = "Exit Fullscreen",
        loadingVideo = "Loading video...",
        videoUnavailableStatus = "Music video stream unavailable",
        upgradingQuality = "Upgrading Quality",
        losslessLabel = "Lossless",
        cachedLabel = "Cached",
        pipelineSourceOfflineDownload = "Offline Download",
        pipelineSourceLocalMusic = "Local Music",
        pipelineSourceAudioStream = "Audio Stream",
        pipelineSourceIdle = "Idle",
        pipelineDspActive = "DSP Active",
        pipelineEqualizer = "Equalizer",
        pipelineLoudnessNorm = "Loudness Norm",
        pipelineNormOff = "Off",
        pipelineNormReplayGainTrack = "ReplayGain (Track)",
        pipelineNormReplayGainAlbum = "ReplayGain (Album)",
        pipelineNormDynamic = "Dynamic (-14 LUFS)",
        jioSaavnStreamUnavailable = "JioSaavn stream unavailable",
        downloadStageStarting = "Starting",
        downloadStageDownloading = "Downloading",
        downloadStageDownloadingVideo = "Downloading video",
        downloadStageSaving = "Saving",
        mixingLabel = "Mixing",
        mixingLoopBars = { bars -> "${bars}-bar loop" },
        mixingBpmGlide = { outBpm, inBpm -> "$outBpm → $inBpm BPM" },
        mixingBeatSync = "Beat Sync",
    ),
    settings = SettingsStrings(
        settingsTitle = "Settings",
        settingsSubtitle = "Audio, theme, cache",
        searchSettingsPlaceholder = "Search settings...",
        searchNoMatch = { q -> "No settings match \"$q\"" },
        sectionAudioQuality = "AUDIO QUALITY",
        sectionTheme = "THEME",
        sectionLanguage = "LANGUAGE",
        sectionGlassMotion = "GLASS & MOTION",
        sectionPlayerCovers = "PLAYER & COVERS",
        catPlayback = "Playback",
        streamingQuality = "Streaming Quality",
        downloadQuality = "Download Quality",
        designTheme = "Design Theme",
        colorAppearance = "Color Appearance",
        appLanguage = "Language",
        appLanguageDesc = "Follow Android system language or pick English / Türkçe / Русский",
        langSystem = "System Default",
        langEnglish = "English",
        langTurkish = "Türkçe",
        langRussian = "Русский",
        langSystemDesc = "Matches your Android device language automatically",
        langEnglishDesc = "Use English across the app",
        langTurkishDesc = "Uygulama genelinde Türkçe kullan",
        langRussianDesc = "Использовать русский язык в приложении",
        themeModeSystem = "System",
        themeModeLight = "Light",
        themeModeDark = "Dark",
        liquidGlass = "Liquid Glass",
        liquidGlassDesc = "Crystal-clear refracted navigation bar and floating chrome",
        liquidGlassApiHint = "Requires Android 13+ (API 33)",
        glassPerformanceMode = "Glass Performance Mode",
        glassPerformanceDesc = "Lighter single-pass glass rendering for smoother scrolling",
        reduceDynamicBlur = "Reduce Dynamic Blur",
        reduceDynamicBlurDesc = "Use crisp static frosted surfaces instead of live lens sampling",
        reduceAnimation = "Reduce Animation",
        reduceAnimationDesc = "Minimize spring transitions and ambient wave motion",
        fullScreenCoverArt = "Full-Screen Cover Art",
        fullScreenCoverArtDesc = "Edge-to-edge dissolving hero cover in portrait Now Playing",
        animatedArtwork = "Animated Cover Art",
        animatedArtworkDesc = "Play looping motion covers where available",
        animatedArtworkCellular = "Animated Art on Cellular",
        animatedArtworkCellularDesc = "Allow motion cover downloads on mobile data",
        artworkTintedPages = "Artwork-Tinted Pages",
        fullScreenDetailCover = "Full-Screen Detail Cover",
        fullScreenDetailCoverDesc = "Stretch album and playlist hero covers behind the top bar",
        showTotalDuration = "Show Queue Duration",
        showTotalDurationDesc = "Display remaining time alongside total track duration",
        playerBackdrop = "Player Backdrop",
        hdrQualitySources = "Quality & Sources",
        footerQualitySources = "Average song size assumes a ~3.5 minute track. Enabled stream extensions and JioSaavn are included automatically when resolving downloads.",
        includeJioSaavnDownloads = "Include JioSaavn",
        includeJioSaavnDownloadsDesc = "Search JioSaavn 320 kbps AAC when resolving highest-quality downloads",
        includeExtensionsDownloads = "Include Extensions in Downloads",
        includeExtensionsDownloadsDesc = "Use enabled stream extensions (e.g. Lossless FLAC) when downloading tracks",
        autoDownloadPlayedFlac = "Auto-Download Played FLAC Tracks",
        autoDownloadPlayedFlacDesc = "Save every played Lossless/FLAC track offline automatically (still cached on disk when off)",
        autoUpgradeDownloadsToFlac = "Auto-Upgrade Lossy Downloads to FLAC",
        autoUpgradeDownloadsToFlacDesc = "Periodically check downloaded Opus/AAC tracks and upgrade to FLAC when available",
        hdrStreamingAccounts = "Streaming Accounts",
        providerActiveTag = "Active",
        providerUseAction = "Use",
        hdrAnonymousUsageStats = "Community & Usage",
        anonymousUsageStatsTitle = "Anonymous Active User Counter",
        anonymousUsageStatsDesc = "Send a deduplicated anonymous daily ping (no account, device ID, or listening data) so the Sonata website can display active user counts.",
        anonymousUsageStatsFooter = "Works identically on GMS and FOSS builds. Uses a one-way salted SHA-256 hash so each device is counted once. Disable anytime to stop pings immediately.",
        wifiOnlyDownloads = "Download over Wi-Fi only",
        wifiOnlyDownloadsDesc = "Avoid mobile data usage for offline tracks",
        autoDownloadLiked = "Auto-download liked songs",
        autoDownloadLikedDesc = "Save tracks offline automatically when starred",
        updateDownloadsFlac = "Update Downloads",
        updateDownloadsFlacDesc = "Scan downloaded Opus tracks now and upgrade any with FLAC available",
        updateDownloadsScanning = { count -> "Checking $count tracks for FLAC…" },
        updateDownloadsProgress = { checked, total, upgraded -> "Checked $checked / $total · $upgraded upgraded to FLAC" },
        updateDownloadsUpgraded = { count -> "Upgraded $count downloads to FLAC" },
        updateDownloadsNoFlacFound = { count -> "Checked $count tracks — no new FLAC versions found" },
        updateDownloadsAlreadyFlac = "All downloaded tracks are already FLAC",
        hdrVideoDownloads = "Music Video Downloads",
        footerVideoDownloads = "When enabled, tracks with an official YouTube Music video also download the video stream for offline Video mode playback.",
        downloadVideosIfAvailable = "Download videos if available",
        downloadVideosIfAvailableDesc = "Save the companion music video offline alongside downloaded tracks",
        videoDownloadQuality = "Video Download Quality",
        videoDl1080Title = "Full HD (1080p)",
        videoDl1080Desc = "Crispest resolution for large screens",
        videoDl1080Size = "~45 MB / video",
        videoDl720Title = "HD (720p)",
        videoDl720Desc = "Sharp detail with balanced storage use",
        videoDl720Size = "~22 MB / video",
        videoDl480Title = "Standard (480p)",
        videoDl480Desc = "Lightweight video for phones",
        videoDl480Size = "~12 MB / video",
        videoDl360Title = "Data Saver (360p)",
        videoDl360Desc = "Smallest file size for offline videos",
        videoDl360Size = "~7 MB / video",
        downloadingVideoStatus = "Downloading music video…",
        hdrStorageLocation = "Storage Location & Space",
        footerStorageLocation = "Existing downloads remain playable from their original folder. New downloads save to the selected storage location.",
        downloadLocation = "Download Location",
        storageLocationInternal = "Internal",
        storageLocationExternal = "External",
        storageInternalDesc = "Private app sandbox; removed on uninstall",
        storageExternalDesc = "Music/Sonata public folder; visible to other players",
        storageInternalLabel = "Internal · Private App Storage",
        storageExternalLabel = "External · Music/Sonata",
        downloadedStorage = "Downloaded Storage",
        removeAllDownloadsConfirmTitle = "Remove all downloads?",
        removeAllDownloadsConfirmBody = { count, bytes -> "This deletes $count downloaded songs ($bytes) from offline storage." },
        deleteAllOfflineSongs = { count -> "Delete all $count offline songs" },
        hdrQueueTransitions = "Queue & Playback",
        autoplayDesc = "Continue playing personalized related tracks when queue finishes",
        crossfade = "Crossfade",
        automixTitle = "Automix",
        automixDesc = "Beat-aligned, vocal-aware transitions powered by Beat This! small0 and Silero VAD",
        aiModels = AiModelsStrings(
            aiModelsHeader = "On-Device AI Models (Hugging Face)",
            aiModelsFooter = "Downloaded directly from Hugging Face, SHA-256 verified, and run privately on your device.",
            aiModelsStatusVerified = "Verified",
            aiModelsStatusInstalled = "Installed",
            aiModelsStatusNotInstalled = "Not downloaded",
            aiModelsRevisionPrefix = "rev",
            aiModelsDownload = "Download",
            aiModelsCheckUpdates = "Check for Updates",
            aiModelsChecking = "Checking Hugging Face…",
            aiModelsAutoUpdateTitle = "Auto-update from Hugging Face",
            aiModelsAutoUpdateDesc = "Check for updated ONNX model revisions on Wi-Fi (24h cooldown)",
            aiModelsAnalyzedCount = { n -> "$n analyzed" },
            aiModelsDiscoveryCount = { n -> "$n discovery" },
            aiModelsClapTitle = "CLAP Audio",
            aiModelsClapDesc = "512-D acoustic embeddings & semantic anchor matching for Discovery Mixes",
            aiModelsClapBadge = "Apache-2.0 · ~34 MB",
            aiModelsBeatThisTitle = "Beat This! small0",
            aiModelsBeatThisDesc = "On-device beat & downbeat tracking for seamless Automix transitions",
            aiModelsBeatThisBadge = "MIT · ~10 MB",
            aiModelsSileroTitle = "Silero VAD",
            aiModelsSileroDesc = "Voice activity detection to avoid vocal clashes during crossfades",
            aiModelsSileroBadge = "MIT · ~0.6 MB",
            mixingBeatThisBadge = "Beat This!",
        ),
        skipSilenceDesc = "Shorten silent gaps during playback",
        sleepTimerFadeOut = "Sleep Timer Fade Out",
        sleepTimerFadeOutDesc = "Gently lower volume over the final seconds before pausing",
        hdrSpeedAndTiming = "Playback Speed",
        hdrHomeFeed = "Home Feed",
        footerHomeFeed = "Customize which shelves appear on the Home tab and how video cards are framed.",
        hideRecents = "Hide Recents",
        hideRecentsDesc = "Hide Last Played and Recently Played shelves on Home",
        hideTopPicks = "Hide Top Picks",
        hideTopPicksDesc = "Hide the Top Picks for You shelf on Home",
        hideHomeMoods = "Hide Find Your Mood",
        hideHomeMoodsDesc = "Hide the mood carousel from Home",
        hideHomeVideos = "Hide Home Videos",
        hideHomeVideosDesc = "Filter out video shelves from the Home feed",
        squareVideoThumbnails = "Square Video Thumbnails",
        squareVideoThumbnailsDesc = "Crop 16:9 music video cards into clean 1:1 album sleeves",
        hideLyricsPreview = "Hide Lyrics Preview",
        hideLyricsPreviewDesc = "Hide the inline synced lyric line above the scrubber",
        blurUnfocusedLyrics = "Blur Unfocused Lyrics",
        blurUnfocusedLyricsDesc = "Softly defocus upcoming and past lyric lines",
        wordByWordSync = "Word-by-Word Sync",
        wordByWordSyncDesc = "Prefer syllable-timed karaoke lyrics when available",
        translateLyricsDesc = "Show translated line beneath original lyrics",
        translationLanguage = "Translation Language",
        romanizeLyricsDesc = "Transliterate Japanese, Korean, and Cyrillic scripts",
        globalLyricOffset = "Global Lyric Offset",
        footerAppearanceTheme = "Each design theme provides a distinct interface layout and supports Light, Dark, or System appearance.",
        hdrDisplayRendering = "Display & Rendering",
        footerDisplayRendering = "Lowering frame rate or enabling Glass Performance Mode reduces GPU usage and improves battery life.",
        refreshRateHigh = "120 Hz High Refresh Rate",
        refreshRateDesc = "Smooth high-refresh scrolling and animations",
        hdrStorageCache = "Storage & Cache",
        downloadedSongs = "Downloaded Songs",
        clearAudioCache = "Clear Audio & Lyrics Cache",
        clearAudioCacheDesc = "Free cached audio segments and synced lyrics",
        pageCacheLabel = "Page Cache",
        cacheLimitLabel = "Cache Budget",
        cacheBreakdownAudio = "Audio Streams",
        cacheBreakdownArtwork = "Artwork",
        cacheBreakdownCanvas = "Animated Covers",
        cacheBreakdownTotal = "Total Cache",
        editLocalMetadata = "Edit Metadata",
        metadataTitle = "Title",
        metadataArtist = "Artist",
        metadataAlbum = "Album",
        metadataAlbumArtist = "Album Artist",
        metadataYear = "Year",
        metadataGenre = "Genre",
        metadataTrackNumber = "Track #",
        metadataComment = "Comment",
        metadataChooseCover = "Choose Cover",
        metadataRemoveCover = "Remove Cover",
        metadataSaveSuccess = "Metadata saved",
        metadataSaveFailed = "Failed to save metadata",
        metadataReadFailed = "Failed to read file metadata",
        clearImageCache = "Clear Image Cache",
        clearImageCacheDesc = "Clear cached album covers and thumbnails from memory and disk",
        hdrPlayerSystem = "Player & System",
        hideStatusBarPlayer = "Hide Status Bar in Player",
        hideStatusBarPlayerDesc = "Use immersive full-height layout while Now Playing is open",
        hideQualityBadge = "Hide Quality Badge",
        hideQualityBadgeDesc = "Hide the audio format pill below the playback scrubber",
        stopMusicOnClose = "Stop Music on Close",
        stopMusicOnCloseDesc = "Stop playback and close media notification when swiping the app away",
        showNerdStats = "Show Nerd Stats",
        showNerdStatsDesc = "Display live codec, bitrate, sample rate, and cache source in Now Playing",
        hdrYtmAccount = "YouTube Music Account",
        connectedStatus = "Connected",
        ytmSessionActive = "YouTube Music session active",
        signInYtmSettingsSubtitle = "Sign in for personalized Home, playlists, and likes",
        signOutDesc = "Clear local YouTube Music session cookies",
        signInYtmTitle = "Sign In to YouTube Music",
        signInYtmDesc = "Open secure in-app browser sign-in",
        hdrAboutUpdates = "About & Updates",
        sonataVersion = "Sonata Version",
        downloadUpdateVersion = { ver -> "Download Update ($ver)" },
        openReleaseApk = "Open release APK download",
        checkForUpdates = "Check for Updates",
        checkingForUpdates = "Checking for Updates...",
        compareGithubReleases = "Compare installed build with GitHub Releases",
        footerStreamingQuality = "Higher streaming tiers prioritize Opus 251 / AAC 320 kbps when available.",
        hdrOrderedHighestToSmallest = "Ordered from Highest to Smallest",
        footerDownloadQuality = "Average per-song size assumes a standard ~3.5 minute track. Actual file size varies by song duration and codec.",
        qualityLossless = "Lossless",
        qualityHigh = "High",
        qualityMedium = "Medium",
        qualityLow = "Low",
        qualityLosslessDetail = "Lossless / Maximum",
        qualityHighDetail = "High (256–320 kbps)",
        qualityMediumDetail = "Medium (128 kbps)",
        qualityLowDetail = "Data Saver (64 kbps)",
        qualityLosslessDesc = "Highest bitrate stream available (with extension support)",
        qualityHighDesc = "Best balance of fidelity and fast startup",
        qualityMediumDesc = "Standard streaming bitrate",
        qualityLowDesc = "Minimal mobile data usage",
        dlHighest = "Highest",
        dlHigh = "High",
        dlStandard = "Standard",
        dlLow = "Data Saver",
        themeBasicDesc = "Monochrome editorial layout overhaul",
        backdropMesh = "Artwork Mesh",
        backdropWaves = "Ambient Waves",
        backdropBlurred = "Blurred Cover",
        backdropMeshDesc = "Rich color mesh baked from album artwork",
        backdropWavesDesc = "Smooth animated ambient palette gradient",
        backdropBlurredDesc = "Full-screen softly blurred cover art",
        loudnessNormalization = "Loudness Normalization",
        loudnessNormalizationDesc = "Keep perceived volume balanced across tracks",
        normModeOff = "Off",
        normModeOffDesc = "Bit-transparent playback without gain adjustment",
        normModeReplayGainTrack = "ReplayGain (Track)",
        normModeReplayGainTrackDesc = "Use per-track ReplayGain tags to balance track loudness",
        normModeReplayGainAlbum = "ReplayGain (Album)",
        normModeReplayGainAlbumDesc = "Preserve relative loudness across tracks in an album",
        normModeDynamic = "Dynamic (-14 LUFS)",
        normModeDynamicDesc = "Real-time adaptive RMS normalization targeting -14 LUFS",
        equalizerTitle = "10-Band Equalizer",
        eqPresetFlat = "Flat",
        eqPresetHarman = "Harman",
        eqPresetBassBoost = "Bass Boost",
        eqPresetDeepSub = "Deep Sub",
        eqPresetVocal = "Vocal",
        eqPresetAcoustic = "Acoustic",
        eqPresetElectronic = "Electronic",
        eqPresetRock = "Rock",
        eqPresetClassical = "Classical",
        eqPresetLateNight = "Late Night",
        eqPresetTrebleSparkle = "Treble Sparkle",
        eqPresetPodcast = "Podcast",
        eqPresetCustom = "Custom",
        storageFreeOf = { free, total -> "$free free of $total" },
    ),
    discord = DiscordStrings(
        catDiscord = "Discord Rich Presence",
        discordSummary = "Mobile Discord RPC and listening status",
        hdrDiscordAccount = "Discord Account",
        hdrDiscordPresence = "Presence Display",
        discordSignInTitle = "Sign In to Discord",
        discordSignInSubtitle = "Authenticate in Discord to share Listening status",
        discordSignInCompleting = "Completing sign-in...",
        discordSignInVerifying = "Verifying Discord session...",
        discordSignInVerifyFailed = "Could not verify Discord session. Tap Retry to check again.",
        discordTokenTab = "Token",
        discordWebTab = "Web",
        discordManualTokenTitle = "Sign in with Discord Token",
        discordManualTokenHint = "Paste your Discord account token to connect Rich Presence directly without WebView.",
        discordManualTokenLabel = "Discord Token",
        discordManualTokenInvalid = "Invalid or expired Discord token.",
        discordSignInAction = "Sign In to Discord",
        discordSignInActionDesc = "Connect your Discord account for mobile Rich Presence",
        discordSignOutAction = "Sign Out of Discord",
        discordSignOutDesc = "Clear local Discord session and stop Rich Presence",
        discordConsentTitle = "Discord Rich Presence Notice",
        discordConsentBody = "Sonata connects directly to Discord's Gateway using your Discord account session so your Listening activity appears on mobile without needing a PC.\n\nYour Discord session credential is stored locally on this device, excluded from settings backups, and never logged or sent anywhere except Discord.",
        discordConsentContinue = "I Understand, Continue",
        discordEnableRpc = "Enable Discord Rich Presence",
        discordEnableRpcDesc = "Broadcast currently playing tracks to your Discord profile",
        discordActivityType = "Activity Type",
        discordActivityListening = "Listening",
        discordActivityPlaying = "Playing",
        discordActivityWatching = "Watching",
        discordActivityCompeting = "Competing",
        discordShowTimestamps = "Show Progress Timestamps",
        discordShowTimestampsDesc = "Display playback progress adjusted for playback speed",
        discordShowArtwork = "Show Track Artwork",
        discordShowArtworkDesc = "Proxy album covers through Discord external assets",
        discordShowButtons = "Show Listen Button",
        discordShowButtonsDesc = "Include a Listen on Sonata button on your activity card",
        discordSimpleSummaryTitle = "Artwork, Song Title & Artist",
        discordSimpleSummaryDesc = "Always includes Listening status, artwork, track title, artist, and permanent \"Listen on <Platform>\" + \"Get Sonata\" buttons.",
        discordStatusLabel = "Connection Status",
        discordStatusConnected = "Connected",
        discordStatusConnectedAs = { user -> "Connected as $user" },
        discordStatusConnecting = "Connecting to Discord Gateway...",
        discordStatusReconnecting = "Reconnecting to Discord...",
        discordStatusDisconnected = "Disconnected",
        discordStatusAuthFailed = "Session expired or rejected — sign in again",
        discordStatusConnectionFailed = "Connection failed",
        discordStatusError = { err -> "Connection error: $err" },
        discordReconnect = "Reconnect Gateway",
        discordWebViewRendererGoneTitle = "Discord sign-in page was stopped by the system",
        discordWebViewRendererGoneBody = "Tap Retry to reload the Discord sign-in page.",
        discordWebViewUnavailableTitle = "WebView is unavailable on this device",
        discordWebViewUnavailableBody = "Could not initialize the system WebView provider. Retry or check Android System WebView.",
        discordWebViewLoadErrorTitle = "Could not load Discord",
        discordWebViewLoadErrorBody = "Check your internet connection, VPN, or Private DNS and try again.",
    ),
    eq = EqStrings(
        eqCustomPresets = "Custom Presets",
        eqSavePreset = "Save Preset",
        eqSavePresetTitle = "Save Equalizer Preset",
        eqPresetNamePlaceholder = "Preset name",
        eqPresetNameHint = "Up to 48 characters; built-in preset names are reserved.",
        eqPresetNameReservedError = "That name is reserved for a built-in preset.",
        eqPresetNameTooLongError = "Preset name must be 48 characters or fewer.",
        eqDeletePreset = "Delete preset",
        eqAutoPerDevice = "Auto EQ per Device",
        eqAutoPerDeviceDesc = "Automatically switch equalizer presets when output device changes",
        eqActiveOutputDevice = "Active Output Device",
        eqDeviceBindingAction = "Device Preset",
        eqDeviceNoPreset = "No preset (keep current)",
        eqSavedDeviceBindings = "Saved Device Bindings",
        eqUnbindDevice = "Remove device binding",
        eqDeviceKindBluetooth = "Bluetooth",
        eqDeviceKindUsb = "USB",
        eqDeviceKindWired = "Wired",
        eqDeviceKindSpeaker = "Speaker",
        eqDeviceKindOther = "Audio Output",
        eqDeviceLabelBluetoothAudio = "Bluetooth Audio",
        eqDeviceLabelUsbAudio = "USB Audio",
        eqDeviceLabelWiredHeadphones = "Wired Headphones",
        eqStudioTitle = "Studio Equalizer",
        eqOpenStudio = "Open Equalizer Studio",
        eqTabGraphic = "Graphic",
        eqTabParametric = "Parametric",
        eqTabToneStage = "Tone & Stage",
        eqBypassAb = "A/B",
        eqBypassed = "Bypassed",
        eqActive = "Active",
        eqPreamp = "Preamp",
        eqAutoHeadroom = "Auto-Headroom",
        eqSoftLimiter = "Soft Limiter",
        eqReset = "Reset",
        eqImportAutoEq = "Import AutoEQ (.txt)",
        eqImportAutoEqSuccess = "AutoEQ profile applied",
        eqImportAutoEqError = "No valid EqualizerAPO filters found in file",
        eqFilterType = "Filter",
        eqFilterPeaking = "Peak (PK)",
        eqFilterLowShelf = "Low Shelf (LS)",
        eqFilterHighShelf = "High Shelf (HS)",
        eqFilterLowPass = "Low Pass (LP)",
        eqFilterHighPass = "High Pass (HP)",
        eqFrequency = "Frequency",
        eqGain = "Gain",
        eqQualityQ = "Q Factor",
        eqBandEnabled = "Band Enabled",
        eqBassTone = "Bass Shelf",
        eqTrebleTone = "Treble Shelf",
        eqStereoBalance = "L / R Balance",
        eqStereoWidth = "Stereo Width",
        eqHeadphoneCrossfeed = "Headphone Crossfeed",
        eqBalanceLeft = "Left",
        eqBalanceCenter = "Center",
        eqBalanceRight = "Right",
    ),
    smartSync = SmartSyncStrings(
        hdrSmartOfflineSync = "Smart Offline Sync",
        footerSmartOfflineSync = "Automatically keeps pinned playlists and Liked Songs cached offline within your storage budget. Existing downloads are never deleted.",
        smartOfflineSync = "Smart Offline Sync",
        smartOfflineSyncDesc = "Keep selected library sources cached offline automatically",
        smartSyncPinnedPlaylists = "Sync pinned playlists",
        smartSyncPinnedPlaylistsDesc = "Download tracks from pinned playlists and albums",
        smartSyncLikedSongs = "Sync Liked Songs",
        smartSyncLikedSongsDesc = "Keep your YouTube Music Liked Songs available offline",
        smartSyncWifiOnly = "Sync on Wi-Fi only",
        smartSyncWifiOnlyDesc = "Pause background sync on metered mobile networks",
        smartSyncPersonalMixes = "Personal Mixes",
        smartSyncPersonalMixesDesc = "Keep generated mixes cached and prune old rotated tracks",
        smartSyncRequireCharging = "Only while charging",
        smartSyncRequireChargingDesc = "Wait until the device is plugged in to sync",
        backgroundChargingAnalysis = "Analyze while charging",
        backgroundChargingAnalysisDesc = "Quietly analyze local tracks while idle and plugged in (offline)",
        smartSyncStorageLimit = "Storage budget",
        smartSyncIntervalLabel = "Sync interval",
        smartSyncIntervalHoursChip = { h -> if (h == 1) "1h" else "${h}h" },
        smartSyncStorageUsage = { used, limitGb -> "$used / $limitGb GB" },
        smartSyncNow = "Sync now",
        smartSyncCancel = "Cancel sync",
        smartSyncRunning = { done, total -> if (total > 0) "Syncing $done / $total…" else "Preparing sync…" },
        smartSyncUpToDate = "Up to date",
        smartSyncPausedWifi = "Paused on metered network",
        smartSyncLimitReached = { limitGb -> "$limitGb GB budget reached" },
        smartSyncNoSources = "Select at least one source",
        smartSyncFailed = "Sync failed",
        smartSyncCompleted = { count -> if (count == 1) "Synced 1 track" else "Synced $count tracks" },
    ),
    servers = EnglishServerStrings,
    themes = EnglishThemeOverhaulStrings,
    lyricShare = EnglishLyricShareStrings,
    audioOutput = EnglishAudioOutputStrings,
    onboarding = EnglishOnboardingStrings,
    fontPicker = EnglishFontPickerStrings,
    overhaulExtra = EnglishOverhaulExtraStrings,
    settingsV2 = EnglishSettingsV2Strings,
    widget = EnglishWidgetStrings,
    accountArtists = EnglishAccountArtistsStrings,
    lyricsProvider = EnglishLyricsProviderStrings,
    providerAuth = EnglishProviderAuthAndDownloadStrings,
)

val TurkishSonataStrings = SonataStrings(
    common = CommonStrings(
        tabHome = "Ana Sayfa",
        tabExplore = "Keşfet",
        tabRadio = "Mix",
        tabLibrary = "Kitaplık",
        tabSearch = "Ara",
        play = "Oynat",
        pause = "Duraklat",
        shuffle = "Karıştır",
        radio = "Radyo",
        save = "Kaydet",
        saved = "Kaydedildi",
        download = "İndir",
        downloaded = "İndirildi",
        share = "Paylaş",
        close = "Kapat",
        cancel = "İptal",
        back = "Geri",
        clear = "Temizle",
        done = "Bitti",
        retry = "Tekrar Dene",
        refresh = "Yenile",
        seeAll = "Tümünü gör",
        signIn = "Giriş Yap",
        signOut = "Çıkış Yap",
        account = "Hesap",
        remove = "Kaldır",
        create = "Oluştur",
        ok = "Tamam",
        reset = "Sıfırla",
        off = "Kapalı",
        homeHeading = "Ana Sayfa",
        exploreHeading = "Keşfet",
        radioHeading = "Mix",
        libraryHeading = "Kitaplık",
        searchPlaceholder = "Şarkı, sanatçı, albüm ara...",
        notSignedInStatus = "Giriş Yapılmadı",
        playSongsToBuildHistory = "Çaldığın şarkılar burada görünecek",
        noDownloadsYet = "Henüz indirilen şarkı yok",
        noDownloadsHint = "Çevrimdışı dinlemek için şarkı veya liste indir",
        playAll = "Tümünü Oynat",
        downloadAll = "Tümünü İndir",
        removeDownload = "İndirmeyi Kaldır",
        removeAllDownloads = "Tüm İndirmeleri Sil",
        removePlaylistDownloads = "İndirilen listeyi kaldır",
        removedPlaylistDownloads = { n ->
            if (n == 0) "Liste çevrimdışı eşitlemesi kapatıldı" else "Liste indirmesi kaldırıldı ($n parça silindi)"
        },
        topSongs = "Popüler Şarkılar",
        releases = "Albümler ve Tekliler",
        fansMightLike = "Hayranların Sevebilecekleri",
        aboutArtist = "Hakkında",
        subscribe = "Abone Ol",
        subscribed = "Abone Olundu",
        addedArtistToast = { name -> "$name takip edildi" },
        removedArtistToast = { name -> "$name kaldırıldı" },
        emptyCollection = "Parça bulunamadı",
        newPlaylist = "Yeni Liste",
        createPlaylist = "Çalma Listesi Oluştur",
        editPlaylist = "Çalma Listesini Düzenle",
        deletePlaylist = "Çalma Listesini Sil",
        deletePlaylistConfirmTitle = "Çalma listesi silinsin mi?",
        deletePlaylistConfirmMessage = { name -> "\"$name\" hesabından ve kitaplığından kalıcı olarak silinecek." },
        deleteAction = "Sil",
        playlistDeletedStatus = { name -> "\"$name\" silindi" },
        failedDeletePlaylist = "Çalma listesi silinemedi",
        playlistName = "Liste adı",
        playlistDescription = "Açıklama (isteğe bağlı)",
        playlistPrivacy = "Gizlilik",
        privacyKeep = "Mevcut kalsın",
        privacyPrivate = "Gizli",
        privacyUnlisted = "Liste dışı",
        privacyPublic = "Herkese açık",
        changeCover = "Kapak Değiştir",
        coverSelected = "Yeni kapak seçildi",
        saving = "Kaydediliyor...",
        editPlaylistHint = "Değişiklikler doğrudan YouTube Music hesabına uygulanır.",
        updateAvailable = "Güncelleme Mevcut",
        downloadNow = "Şimdi İndir",
        installNow = "Şimdi Kur",
        later = "Sonra",
        downloadingApk = "APK indiriliyor...",
        offlineLibrary = "Çevrimdışı Kitaplık",
        offlinePlaylist = "Çevrimdışı Çalma Listesi",
        artistDefault = "Sanatçı",
        unknownArtist = "Bilinmeyen Sanatçı",
        unknownAlbum = "Bilinmeyen Albüm",
        variousArtists = "Çeşitli Sanatçılar",
        unknownTrack = "Bilinmeyen Parça",
        badgeLocal = "Yerel",
        nothingToUpdate = "Güncellenecek bir şey yok",
        signInToEditPlaylists = "Çalma listelerini düzenlemek için YouTube Music'e giriş yap",
        selectAtLeastOnePlaylist = "En az bir çalma listesi seç",
        playlistNameEmpty = "Çalma listesi adı boş olamaz",
        noProviderMatchFound = "Bazı parçalar seçili müzik hizmetinde bulunamadı.",
        failedUpdatePlaylist = "Çalma listesi güncellenemedi",
        failedCreatePlaylist = "Çalma listesi oluşturulamadı",
        failedUploadCover = "Çalma listesi kapağı yüklenemedi",
        updatedPlaylistAndCover = "Çalma listesi ve kapak güncellendi",
        updatedPlaylistCover = "Çalma listesi kapağı güncellendi",
        updatedPlaylist = "Çalma listesi güncellendi",
        addingToPlaylistStatus = "Çalma listesine ekleniyor...",
        creatingPlaylistStatus = { name -> "$name oluşturuluyor..." },
        createdPlaylistStatus = { name -> "\"$name\" oluşturuldu" },
        addedSingleTrackToPlaylists = { title, count -> "$title, $count çalma listesine eklendi" },
        addedTracksToPlaylistsCount = { tracks, playlists -> "$tracks parça $playlists çalma listesine eklendi" },
        addedToSomePlaylists = { ok, total -> "$ok / $total çalma listesine eklendi" },
        alreadyInPlaylist = "Zaten bu çalma listesinde",
        alreadyAddedBadge = "Zaten listede",
        couldNotAddToPlaylist = "Çalma listesine eklenemedi",
        removedFromPlaylistStatus = "Çalma listesinden kaldırıldı",
        couldNotRemoveFromPlaylist = "Çalma listesinden kaldırılamadı",
        noTracksInCollection = { title -> "$title içinde parça bulunamadı" },
        loadingNamedStatus = { title -> "$title yükleniyor..." },
        openingNamedStatus = { title -> "$title açılıyor..." },
        tracksInCollectionStatus = { count, title -> "$title içinde $count parça" },
        offlineSongsCount = { count -> "$count çevrimdışı şarkı" },
        offlinePlaylistSongsCount = { count -> "$count çevrimdışı liste şarkısı" },
        downloadedSongsCount = { count -> "$count indirilen şarkı" },
        pinned = "Sabitlenenler",
        pinToLibrary = "Sabitle",
        unpinFromLibrary = "Sabitlemeyi Kaldır",
        addToLibrary = "Kitaplığa Ekle",
        removeFromLibrary = "Kitaplıktan Kaldır",
        pinnedStatus = { title -> "\"$title\" sabitlendi" },
        unpinnedStatus = { title -> "\"$title\" sabitlemesi kaldırıldı" },
        addedToLibraryStatus = { title -> "\"$title\" kitaplığa eklendi" },
        removedFromLibraryStatus = { title -> "\"$title\" kitaplıktan kaldırıldı" },
        removeFromLastPlayed = "Son Çalınanlardan Kaldır",
        playing = "Çalıyor",
        paused = "Duraklatıldı",
        trackOptions = "Parça seçenekleri",
        clearSearch = "Aramayı temizle",
        selectedTracks = "Seçilen Parçalar",
        saveToPlaylists = "Çalma listelerine kaydet",
        selected = "Seçildi",
        couldNotReadImage = "Seçilen görsel okunamadı",
        savedImageToGallery = "Görsel Pictures/Sonata klasörüne kaydedildi",
        failedToSaveImage = "Görsel kaydedilemedi",
        showLess = "Daha az göster",
        showMore = "Daha fazla",
        shareArtist = "Sanatçıyı paylaş",
        playPopularTracks = "Popüler parçaları çal",
        playSample = "Önizlemeyi çal",
        following = "Takip ediliyor",
        follow = "Takip et",
        activeDownloadsHeader = { n -> "AKTİF İNDİRMELER ($n)" },
        cancelDownload = "İndirmeyi iptal et",
        deleteDownload = "İndirmeyi sil",
        wifiOnlyChip = { on -> if (on) "Wi-Fi: Açık" else "Wi-Fi: Kapalı" },
        tracksCountWithDuration = { count, mins ->
            val countLabel = "$count şarkı"
            if (mins > 0L) "$countLabel, $mins dakika" else countLabel
        },
        shareTrackCountBadge = { count -> "$count PARÇA" },
        shareEyebrowSong = "ŞARKI",
        shareEyebrowAlbum = "ALBÜM",
        shareEyebrowPlaylist = "ÇALMA LİSTESİ",
        shareEyebrowArtist = "SANATÇI",
        ytmWebViewRendererGoneTitle = "Oturum açma sayfası yeniden başlatılmalı",
        ytmWebViewRendererGoneBody = "Giriş işlemini güvenli biçimde sürdürmek için yeniden deneyin.",
        ytmWebViewUnavailableTitle = "WebView kullanılamıyor",
        ytmWebViewUnavailableBody = "Sistem WebView sağlayıcısı yüklenemedi. Tekrar deneyin veya Android Sistem WebView'i güncelleyin.",
        updateSignatureMismatch = "İndirilen APK imzası yüklü uygulama ile eşleşmiyor",
        quickToggleGlass = "Cam",
        quickToggleMotionArt = "Hareketli Kapak",
        quickToggleLight = "Basic Açık",
        quickToggleDark = "Basic Koyu",
        quickToggleAuto = "Otomatik",
        translationLangName = { code ->
            when (code.lowercase(Locale.ROOT)) {
                "auto" -> "Otomatik (Uygulama Dili)"
                "en" -> "İngilizce"
                "tr" -> "Türkçe"
                "ru" -> "Rusça"
                "es" -> "İspanyolca"
                "ja" -> "Japonca"
                "ko" -> "Korece"
                "de" -> "Almanca"
                else -> code.uppercase(Locale.ROOT)
            }
        },
        importPlaylist = "Liste İçe Aktar (M3U8 / JSON)",
        exportM3u8 = "M3U8 Dışa Aktar",
        exportJson = "JSON Dışa Aktar",
        removeDuplicates = "Yinelenenleri Kaldır",
        playlistExported = { name, format -> "\"$name\" ($format) dışa aktarıldı" },
        playlistExportFailed = { err ->
            if (err.isBlank()) "Liste dışa aktarılamadı" else "Dışa aktarma başarısız: $err"
        },
        playlistImported = { name, count -> "\"$name\" içe aktarıldı ($count parça)" },
        playlistImportFailed = { err ->
            if (err.isBlank()) "Liste içe aktarılamadı" else "İçe aktarma başarısız: $err"
        },
        playlistImportTooLarge = "Çalma listesi dosyası 16 MiB sınırını aşıyor",
        playlistDedupRemoved = { count -> "$count yinelenen parça kaldırıldı" },
        playlistDedupNone = "Yinelenen parça bulunamadı",
        playlistDedupPersonalOnly = "Yinelenen kaldırma yalnızca kişisel listelerde kullanılabilir",
        importedPlaylistDefaultName = "İçe Aktarılan Liste",
    ),
    feed = FeedStrings(
        topPicksForYou = "Senin İçin Seçilenler",
        lastPlayed = "Son Çalınanlar",
        quickPicks = "Hızlı seçimler",
        recentSearches = "Son aramalar",
        listeningHistory = "Geçmiş",
        downloads = "İndirilenler",
        playlists = "Çalma Listeleri",
        likedSongs = "Beğenilen Şarkılar",
        dislikedSongs = "Beğenilmeyen Şarkılar",
        dislikedSongsSubtitle = "Önerilerden gizlenen şarkılar",
        dislikedSongsEmpty = "Henüz beğenilmeyen şarkı yok",
        reorderSongs = "Şarkıları Sırala",
        doneReordering = "Bitti",
        reorderHint = "Sıralamak için sürükle veya okları kullan",
        moveUp = "Yukarı taşı",
        moveDown = "Aşağı taşı",
        albums = "Albümler",
        artists = "Sanatçılar",
        songs = "Şarkılar",
        samples = "Örnekler",
        videos = "Videolar",
        signInBannerTitle = "YouTube Music ile giriş yap",
        signInBannerSubtitle = "Çalma listelerini, beğenileri ve Extreme ses kalitesini eşitle",
        recentSearchesSubtitle = "Son aramalar",
        quickControls = "Hızlı Kontroller",
        refreshHomeMixes = "Ana Sayfa ve Miksleri Yenile",
        curatedForYou = "SENİN İÇİN SEÇİLDİ",
        discoveryStation = "Keşif İstasyonu",
        myStation = "Kişisel İstasyonum",
        userStationSuffix = { name -> "$name İstasyonu" },
        artistMixDefaultTitle = "Favori Miks",
        artistMixFeaturing = { artist -> "$artist ve benzerleri" },
        artistMixDefaultSubtitle = "Kişiselleştirilmiş sanatçı miksi",
        newReleaseEyebrow = "YENİ ÇIKAN",
        featuredPlaylistEyebrow = "ÖNE ÇIKAN LİSTE",
        featuredChartEyebrow = "ÖNE ÇIKAN LİSTELER",
        updatedPlaylistEyebrow = "GÜNCELLENEN LİSTE",
        findYourMood = "Ruh Halini Seç",
        yourPlaylists = "Çalma Listelerin",
        playlistLabel = "Çalma Listesi",
        albumLabel = "Albüm",
        singleLabel = "Tekli",
        trackLabel = "Parça",
        radioMixEyebrow = "RADYO MİKSİ",
        featuredMixes = "Öne Çıkan Miksler",
        featuredStation = "Öne Çıkan İstasyon",
        artistAndTrackStations = "Sanatçı ve Parça İstasyonları",
        moodAndGenreStations = "Ruh Hali ve Tür İstasyonları",
        artistRadioTitle = { artist -> "$artist Radyosu" },
        basedOnTrack = { title -> "$title temel alınarak" },
        trendingViralHits = "Trendler ve Popülerler",
        recentlyPlayedFallback = "Son Çalınanlar",
        allMoodsAndGenres = "Ruh Halleri ve Türler",
        forgottenFavorites = "Unutulan Favoriler",
        recommendedAlbums = "Önerilen Albümler",
        newReleases = "Yeni Çıkanlar",
        trending = "Trendler",
        charts = "Listeler",
        similarArtists = "Benzer Sanatçılar",
        fromYourLibrary = "Kitaplığından",
        mixedForYou = "Senin İçin Mikslendi",
        shelfSignatureMixes = "Öne çıkan miksler",
        fanCount = { n -> "$n hayran" },
        topArtists = "Popüler Sanatçılar",
        mostPlayedArtists = "En Çok Dinlenen Sanatçılar",
        topAlbums = "Popüler Albümler",
        topPlaylists = "Popüler Çalma Listeleri",
        mostStreamed = "En Çok Dinlenenler",
        popular = "Popülerler",
        yourMix = "Miksin",
        mixesAndStations = "Miksler ve İstasyonlar",
        deezerCurated = "Deezer Seçkileri",
        qobuzCurated = "Qobuz Seçkileri",
        idealDiscography = "İdeal Diskografi",
        pressAwards = "Basın Ödülleri",
        freshPlaylists = "Yeni Çalma Listeleri",
        editorsPicks = "Editörün Seçimleri",
        trendingPlaylists = "Trend Çalma Listeleri",
        madeForYou = "Senin İçin",
        featuredAlbums = "Öne Çıkan Albümler",
        genrePlaylists = "Türlere Göre Çalma Listeleri",
        deezerStations = "Deezer İstasyonları",
        moodAndThemeMixes = "Ruh Hali ve Tema Miksleri",
        qobuzEditorialStations = "Qobuz Editör İstasyonları",
        curatedMixes = "Seçilmiş Miksler",
        recommendedForYou = "Senin İçin Önerilenler",
        dailyDiscovery = "Günlük Keşif",
        staffPicks = "Editör Seçimleri",
        essentialAlbums = "Temel Albümler",
        radioStations = "Radyo İstasyonları",
        topWorldwide = "Dünya Çapında Popüler",
        infinitePersonalizedMix = "Sınırsız kişisel miks",
        deezerMix = "Deezer Miksi",
        shelfYourMixes = "Mikslerin",
        shelfMoodMixes = "Ruh hali miksleri",
        musicVideos = "Müzik Videoları",
        moodRelax = "Rahatla",
        moodWorkout = "Antrenman",
        moodEnergize = "Enerji",
        moodFocus = "Odaklan",
        moodCommute = "Yolculuk",
        moodParty = "Parti",
        moodSleep = "Uyku",
        moodFeelGood = "İyi Hisset",
        moodRomance = "Romantik",
        moodSad = "Hüzünlü",
        moodChill = "Sakin",
        moodPodcasts = "Podcast'ler",
        featuredPlaylistsForYou = "Senin için öne çıkan listeler",
        fromTheCommunity = "Topluluktan",
        singlesAndEps = "Tekliler ve EP'ler",
        singles = "Tekliler",
        newReleasesForYou = "Senin için yeni çıkanlar",
        coversAndRemixes = "Cover ve remiksler",
        livePerformances = "Canlı performanslar",
        featuredOn = "Yer aldığı listeler",
        latestRelease = "Son Çıkan",
        albumsAndSingles = "Albümler ve Tekliler",
        similarToPrefix = { x -> "$x benzerleri" },
        moreFromPrefix = { x -> "$x sanatçısından daha fazlası" },
        becauseYouListenedToPrefix = { x -> "$x dinlediğin için" },
        recentlyPlayedSubtitle = "Son çalınan",
        personalizedShelvesCount = { n -> "$n kişiselleştirilmiş raf" },
        searchingQueryStatus = { q -> "\"$q\" aranıyor..." },
        noSearchResults = "Sonuç bulunamadı",
        searchResultsHeader = { q -> "Arama: $q" },
        songsFoundCount = { n -> "$n şarkı bulundu" },
        songsFoundYtmJioCount = { n -> "$n şarkı bulundu (YTM + JioSaavn)" },
        songsFoundJioCount = { n -> "$n şarkı bulundu (JioSaavn)" },
        searchErrorStatus = { msg -> "Arama hatası: $msg" },
        homeErrorStatus = { msg -> "Ana sayfa hatası: $msg" },
        artistErrorStatus = { msg -> "Sanatçı hatası: $msg" },
        collectionErrorStatus = { msg -> "Koleksiyon hatası: $msg" },
        personalizedStationEyebrow = "KİŞİSELLEŞTİRİLMİŞ İSTASYON",
        sonataListenerPlaceholder = "SONATA DİNLEYİCİSİ",
        yourListeningExperienceEyebrow = "DİNLEME DENEYİMİN",
        memberSinceEyebrow = "ÜYELİK\nBAŞLANGICI",
    ),
    player = PlayerStrings(
        audioPipeline = "Ses Hattı",
        audioPipelineSubtitle = "Kodek ve bit derinliği",
        autoplay = "Sonsuz Çalma",
        autoplayOn = "Sonsuz çalma açıldı",
        autoplayOff = "Sonsuz çalma kapatıldı",
        repeatOff = "Tekrarlama kapalı",
        repeatAll = "Çalma listesini tekrarla",
        repeatOne = "Tek parçayı tekrarla",
        loadingYoutubeMusic = "YouTube Music yükleniyor...",
        startingRadio = "Sonsuz radyo başlatılıyor...",
        radioUnavailable = "Radyo şu anda başlatılamadı",
        startingPersonalMix = "Kişisel miks başlatılıyor...",
        startingDiscoveryMix = "Keşif miksi başlatılıyor...",
        sleepTimerPaused = "Uyku zamanlayıcısı oynatmayı duraklattı",
        resolving = "Çözümleniyor...",
        offlineLabel = "Çevrimdışı",
        liveStream = "Canlı Yayın",
        noTrackPlaying = "Hiçbir şey çalmıyor",
        playingTrackStatus = { title -> "Çalınıyor: $title" },
        playingTrackOfflineStatus = { title -> "Çalınıyor: $title (Çevrimdışı)" },
        resolvingTrackStatus = { title -> "Yükleniyor: $title..." },
        addedToPlayNextStatus = { n -> "Sonra çal sırasına $n parça eklendi" },
        addedToQueueStatus = { n -> "Sıraya $n parça eklendi" },
        playingNextStatus = { title -> "Sıradaki parça: $title" },
        addedTrackToQueueStatus = { title -> "Sıraya eklendi: $title" },
        mediaCacheClearedStatus = "Medya ve şarkı sözü önbelleği temizlendi",
        imageCacheClearedStatus = "Görsel önbelleği temizlendi",
        updateCheckFailed = "Güncelleme denetimi başarısız oldu",
        offlinePlaybackError = { msg -> "Çevrimdışı oynatma hatası: $msg" },
        lyrics = "Şarkı Sözleri",
        queue = "Sıra",
        upNext = "Sıradakiler",
        loadingLyrics = "Şarkı sözleri yükleniyor...",
        noLyricsAvailable = "Şarkı sözü bulunamadı",
        favorite = "Favori",
        options = "Seçenekler",
        previous = "Önceki",
        next = "Sonraki",
        tracksCount = { n -> "$n parça" },
        savedCount = { n -> "$n kayıtlı" },
        wordSynced = "Kelime Eşzamanlı",
        syncedLabel = "Eşzamanlı",
        unavailableLabel = "Mevcut Değil",
        lyricsTiming = "Zamanlama Kaydırma",
        syncLyrics = "Hizala",
        translateLyrics = "Sözleri Çevir",
        romanizeLyrics = "Okunuşu Göster",
        sourceLabel = { src -> "Kaynak: $src" },
        playNext = "Sonra Oynat",
        addToQueue = "Sıraya Ekle",
        addToPlaylist = "Çalma Listesine Ekle",
        removeFromPlaylist = "Çalma Listesinden Kaldır",
        startRadio = "Radyoyu Başlat",
        goToArtist = "Sanatçıya Git",
        songInfo = "Parça Bilgisi",
        like = "Beğen",
        unlike = "Beğeniyi Kaldır",
        dislike = "Beğenme",
        undislike = "Beğenmemeyi Kaldır",
        dislikedTrackStatus = { title -> "Beğenilmedi: $title" },
        removedDislikeTrackStatus = { title -> "Beğenmeme kaldırıldı: $title" },
        downloadNotifChannelName = "Çevrimdışı İndirmeler",
        downloadNotifTitle = { total -> "$total şarkı indiriliyor" },
        downloadNotifProgress = { completed, total, remaining ->
            "$completed / $total tamamlandı · $remaining kaldı"
        },
        downloadNotifCompleteTitle = "İndirmeler tamamlandı",
        downloadNotifCompleteBody = { total -> "$total / $total şarkı indirildi" },
        downloadNotifWaitingWifi = "Wi-Fi bekleniyor…",
        downloadNotifWaitingNetwork = "İnternet bağlantısı bekleniyor…",
        playCollection = "Oynat",
        shufflePlay = "Karıştır",
        openAlbum = "Albümü Aç",
        openPlaylist = "Listeyi Aç",
        sleepTimer = "Uyku Zamanlayıcısı",
        sleepOff = "Kapalı",
        sleepEndOfTrack = "Parça Sonunda",
        sleepMinutesRemaining = { m -> "$m dk kaldı" },
        audioControls = "Ses Kontrolleri",
        playbackSpeed = "Oynatma Hızı",
        skipSilence = "Sessizliği Atla",
        shareCardTitle = "Paylaş",
        copyLink = "Bağlantıyı Kopyala",
        shareMore = "Diğer",
        audioPipelineCodec = "Kodek",
        audioPipelineBitrate = "Bit Hızı",
        audioPipelineSampleRate = "Örnekleme Hızı",
        audioPipelineOutput = "Çıkış Yolu",
        audioPipelineSource = "Kaynak",
        audioPipelineBitTransparent = "Bit-birebir çıkış (yeniden örnekleme/DSP yok)",
        wifiOnlyDownloadBlocked = "İndirmeler için Wi-Fi gerekli (Yalnızca Wi-Fi açık)",
        alreadyDownloadedNamed = { title -> "Zaten indirildi: $title" },
        alreadyDownloadedShort = "Zaten indirildi",
        downloadingNamed = { title -> "$title indiriliyor..." },
        downloadFailedStreamUnavailable = "İndirme başarısız: akış bulunamadı",
        extensionVerificationTitle = "Eklentiyi doğrula",
        extensionOpenBrowser = "Tarayıcı",
        extensionUseInApp = "Uygulamada devam et",
        extensionVerificationDescription = "Oynatma ve indirmeyi sürdürmek için doğrulamayı tamamlayın",
        extensionGrantPlaceholder = "Grant veya geri dönüş bağlantısını yapıştırın",
        extensionApplyGrant = "Uygula",
        extensionSessionVerified = "Eklenti oturumu doğrulandı",
        extensionVerificationFailed = "Eklenti doğrulaması başarısız. Lütfen tekrar deneyin.",
        extensionVerifyAction = "Doğrula",
        extensionVerifyBannerSubtitle = "Kayıpsız oturumu yenilemek için dokun",
        downloadFailedShort = "İndirme başarısız",
        downloadFailedNamed = { msg -> "İndirme başarısız: $msg" },
        downloadedNamed = { title -> "$title indirildi" },
        allTracksAlreadyDownloaded = { count -> "$count parçanın tümü zaten indirildi" },
        allTracksAlreadyDownloadedShort = "Tüm parçalar zaten indirildi",
        downloadingTracksCount = { count -> "$count parça indiriliyor..." },
        downloadsClearedStatus = "İndirilenler temizlendi",
        removedFromCacheStatus = "Önbellekten kaldırıldı",
        signingInYtmStatus = "YouTube Music'e giriş yapılıyor...",
        signedInAsStatus = { name -> "$name olarak giriş yapıldı" },
        signedInYtmStatus = "YouTube Music'e giriş yapıldı",
        ytmSessionMissing = "YouTube Music girişini tamamlayıp tekrar dene.",
        ytmConfirmLogin = "Bu hesabı Sonata’da kullanmak için Giriş yap’a dokun.",
        ytmSaveFailed = "Oturum kaydedilemedi. Tekrar dene.",
        ytmSignOutFailed = "Kayıtlı oturum silinemedi. Tekrar dene.",
        signedOutStatus = "Çıkış yapıldı",
        engineInitErrorStatus = { msg -> "Motor başlatma hatası: $msg" },
        recoveringStreamStatus = "Akış kurtarılıyor...",
        playbackStoppedStatus = { msg -> "Oynatma durdu: $msg" },
        playbackErrorStatus = { msg -> "Oynatma hatası: $msg" },
        playFailedStatus = { msg -> "Oynatma başarısız: $msg" },
        streamBadgeError = "Hata",
        updateOpeningInstaller = "Yükleyici açılıyor...",
        updatePermissionRequired = "Sonata için 'Bilinmeyen uygulamalara izin ver'i açıp Kur'a dokunun.",
        updateNoApkAsset = "Bu sürümde APK dosyası bulunamadı.",
        updateStartingDownload = "İndirme başlatılıyor...",
        updateInstallingVersion = { ver -> "Sonata v$ver kuruluyor..." },
        updateApkMissingRetry = "İndirilen APK bulunamadı; lütfen tekrar deneyin.",
        musicMode = "Müzik",
        videoMode = "Video",
        videoQualityWarningTitle = "Video Modunda Ses Kalitesi",
        videoQualityWarningBody = "Video moduna geçtiğinde müzik videosunun ses akışı oynatılır; ses kalitesi Müzik moduna göre düşebilir.",
        doNotShowAgain = "Bir daha gösterme",
        switchToVideo = "Video Moduna Geç",
        videoQuality = "Video Kalitesi",
        videoQualityAuto = "Otomatik",
        fullscreen = "Tam Ekran",
        exitFullscreen = "Tam Ekrandan Çık",
        loadingVideo = "Video yükleniyor...",
        videoUnavailableStatus = "Müzik videosu oynatılamadı",
        upgradingQuality = "Kalite Yükseltiliyor",
        losslessLabel = "Kayıpsız",
        cachedLabel = "Önbellekte",
        pipelineSourceOfflineDownload = "Çevrimdışı İndirme",
        pipelineSourceLocalMusic = "Yerel Müzik",
        pipelineSourceAudioStream = "Ses Akışı",
        pipelineSourceIdle = "Boşta",
        pipelineDspActive = "DSP Etkin",
        pipelineEqualizer = "Ekolayzer",
        pipelineLoudnessNorm = "Ses Dengeleme",
        pipelineNormOff = "Kapalı",
        pipelineNormReplayGainTrack = "ReplayGain (Parça)",
        pipelineNormReplayGainAlbum = "ReplayGain (Albüm)",
        pipelineNormDynamic = "Dinamik (-14 LUFS)",
        jioSaavnStreamUnavailable = "JioSaavn akışı kullanılamıyor",
        downloadStageStarting = "Başlatılıyor",
        downloadStageDownloading = "İndiriliyor",
        downloadStageDownloadingVideo = "Video indiriliyor",
        downloadStageSaving = "Kaydediliyor",
        mixingLabel = "Karıştırılıyor",
        mixingLoopBars = { bars -> "$bars ölçü döngü" },
        mixingBpmGlide = { outBpm, inBpm -> "$outBpm → $inBpm BPM" },
        mixingBeatSync = "Ritim Eşitleme",
    ),
    settings = SettingsStrings(
        settingsTitle = "Ayarlar",
        settingsSubtitle = "Ses, tema, önbellek",
        searchSettingsPlaceholder = "Ayarlarda ara...",
        searchNoMatch = { q -> "\"$q\" ile eşleşen ayar yok" },
        sectionAudioQuality = "SES KALİTESİ",
        sectionTheme = "TEMA",
        sectionLanguage = "DİL",
        sectionGlassMotion = "CAM VE HAREKET",
        sectionPlayerCovers = "OYNATICI VE KAPAKLAR",
        catPlayback = "Oynatma",
        streamingQuality = "Yayın Kalitesi",
        downloadQuality = "İndirme Kalitesi",
        designTheme = "Tasarım Teması",
        colorAppearance = "Renk Görünümü",
        appLanguage = "Dil",
        appLanguageDesc = "Android sistem dilini izle veya English / Türkçe / Русский seç",
        langSystem = "Sistem Dili",
        langEnglish = "English",
        langTurkish = "Türkçe",
        langRussian = "Русский",
        langSystemDesc = "Android cihaz dilini otomatik izler",
        langEnglishDesc = "Uygulama genelinde İngilizce kullan",
        langTurkishDesc = "Uygulama genelinde Türkçe kullan",
        langRussianDesc = "Uygulama genelinde Rusça kullan",
        themeModeSystem = "Sistem",
        themeModeLight = "Açık",
        themeModeDark = "Koyu",
        liquidGlass = "Liquid Glass",
        liquidGlassDesc = "Kristal berraklığında kırılımlı gezinme çubuğu ve cam katmanlar",
        liquidGlassApiHint = "Android 13+ (API 33) gerektirir",
        glassPerformanceMode = "Cam Performans Modu",
        glassPerformanceDesc = "Daha akıcı kaydırma için hafif tek geçişli cam çizimi",
        reduceDynamicBlur = "Dinamik Bulanıklığı Azalt",
        reduceDynamicBlurDesc = "Canlı lens örneklemesi yerine keskin sabit buzlu yüzey kullan",
        reduceAnimation = "Animasyonu Azalt",
        reduceAnimationDesc = "Yay geçişlerini ve arka plan dalga hareketlerini azalt",
        fullScreenCoverArt = "Tam Ekran Kapak Görseli",
        fullScreenCoverArtDesc = "Dikey Oynatıcı ekranında kenardan kenara kapak",
        animatedArtwork = "Hareketli Kapak Görseli",
        animatedArtworkDesc = "Uygun parçalarda hareketli kapakları oynat",
        animatedArtworkCellular = "Hücresel Veride Hareketli Kapak",
        animatedArtworkCellularDesc = "Mobil veride hareketli kapak indirmeye izin ver",
        artworkTintedPages = "Kapağa Göre Renklenen Sayfalar",
        fullScreenDetailCover = "Tam Ekran Detay Kapağı",
        fullScreenDetailCoverDesc = "Albüm ve liste kapaklarını üst çubuğun arkasına yay",
        showTotalDuration = "Toplam Süreyi Göster",
        showTotalDurationDesc = "İlerleme çubuğunda kalan süre yerine toplam süreyi göster",
        playerBackdrop = "Oynatıcı Arka Planı",
        hdrQualitySources = "Kalite ve Kaynaklar",
        footerQualitySources = "Ortalama boyut ~3,5 dakikalık parça varsayar. Açık stream eklentileri ve JioSaavn indirmelerde otomatik olarak dahil edilir.",
        includeJioSaavnDownloads = "JioSaavn Dahil Et",
        includeJioSaavnDownloadsDesc = "En yüksek kaliteli indirmelerde JioSaavn 320 kbps AAC ara",
        includeExtensionsDownloads = "İndirmelere Eklentileri Dahil Et",
        includeExtensionsDownloadsDesc = "Şarkı indirirken açık stream eklentilerini (Lossless FLAC vb.) kullan",
        autoDownloadPlayedFlac = "Çalınan FLAC Parçaları Otomatik İndir",
        autoDownloadPlayedFlacDesc = "Kayıpsız/FLAC çalan her parçayı kalıcı indirir (kapalıysa da önbelleğe alınır)",
        autoUpgradeDownloadsToFlac = "İndirmeleri Otomatik FLAC'a Yükselt",
        autoUpgradeDownloadsToFlacDesc = "İndirilen Opus/AAC parçaları arka planda kontrol edip FLAC sürümü varsa yükselt",
        hdrStreamingAccounts = "Müzik Hesapları",
        providerActiveTag = "Aktif",
        providerUseAction = "Kullan",
        hdrAnonymousUsageStats = "Topluluk ve Kullanım",
        anonymousUsageStatsTitle = "Anonim Aktif Kullanıcı Sayacı",
        anonymousUsageStatsDesc = "Web sitesinde aktif kullanıcı sayısını göstermek için günde en fazla bir kez anonim sinyal gönderir (hesap, dinleme geçmişi veya kişisel veri içermez).",
        anonymousUsageStatsFooter = "GMS ve FOSS sürümlerinde aynı şekilde çalışır. Tek yönlü tuzlu SHA-256 özeti ile her cihaz yalnızca bir kez sayılır. İstediğin zaman kapatabilirsin.",
        wifiOnlyDownloads = "Yalnızca Wi-Fi ile indir",
        wifiOnlyDownloadsDesc = "Çevrimdışı parçalar için mobil veri kullanımını önle",
        autoDownloadLiked = "Beğenilenleri otomatik indir",
        autoDownloadLikedDesc = "Beğenilen parçaları otomatik olarak çevrimdışı kaydet",
        updateDownloadsFlac = "İndirmeleri Güncelle",
        updateDownloadsFlacDesc = "İndirilen Opus şarkıları hemen tara ve FLAC sürümü olanları yükselt",
        updateDownloadsScanning = { count -> "$count şarkı FLAC için taranıyor…" },
        updateDownloadsProgress = { checked, total, upgraded -> "$checked / $total tarandı · $upgraded FLAC'a yükseltildi" },
        updateDownloadsUpgraded = { count -> "$count indirme FLAC olarak güncellendi" },
        updateDownloadsNoFlacFound = { count -> "$count şarkı tarandı — yeni FLAC sürümü bulunamadı" },
        updateDownloadsAlreadyFlac = "İndirilen tüm şarkılar zaten FLAC",
        hdrVideoDownloads = "Müzik Videosu İndirmeleri",
        footerVideoDownloads = "Açık olduğunda resmi YouTube Music videosu bulunan parçalar çevrimdışı Video modu için video akışını da indirir.",
        downloadVideosIfAvailable = "Varsa videoları da indir",
        downloadVideosIfAvailableDesc = "İndirilen parçaların yanında müzik videosunu da çevrimdışı kaydet",
        videoDownloadQuality = "Video İndirme Kalitesi",
        videoDl1080Title = "Full HD (1080p)",
        videoDl1080Desc = "Büyük ekranlar için en net çözünürlük",
        videoDl1080Size = "~45 MB / video",
        videoDl720Title = "HD (720p)",
        videoDl720Desc = "Dengeli depolama ile keskin görüntü",
        videoDl720Size = "~22 MB / video",
        videoDl480Title = "Standart (480p)",
        videoDl480Desc = "Telefonlar için hafif video",
        videoDl480Size = "~12 MB / video",
        videoDl360Title = "Veri Tasarrufu (360p)",
        videoDl360Desc = "Çevrimdışı videolar için en küçük dosya boyutu",
        videoDl360Size = "~7 MB / video",
        downloadingVideoStatus = "Müzik videosu indiriliyor…",
        hdrStorageLocation = "Depolama Konumu ve Alan",
        footerStorageLocation = "Mevcut indirmeler özgün klasöründen çalmaya devam eder. Yeni indirmeler seçilen konuma kaydedilir.",
        downloadLocation = "İndirme Konumu",
        storageLocationInternal = "Dahili",
        storageLocationExternal = "Harici",
        storageInternalDesc = "Özel uygulama alanı; uygulama silinince silinir",
        storageExternalDesc = "Music/Sonata ortak klasörü; diğer oynatıcılar görür",
        storageInternalLabel = "Dahili · Özel Uygulama Depolaması",
        storageExternalLabel = "Harici · Music/Sonata",
        downloadedStorage = "İndirilenler Depolaması",
        removeAllDownloadsConfirmTitle = "Tüm indirmeler silinsin mi?",
        removeAllDownloadsConfirmBody = { count, bytes -> "Bu işlem çevrimdışı depolamadan $count indirilen şarkıyı ($bytes) kalıcı olarak siler." },
        deleteAllOfflineSongs = { count -> "Tüm $count çevrimdışı şarkıyı sil" },
        hdrQueueTransitions = "Sıra ve Oynatma",
        autoplayDesc = "Liste veya sıra bittiğinde kişiselleştirilmiş benzer şarkılarla devam et",
        crossfade = "Geçiş (Crossfade)",
        automixTitle = "Automix",
        automixDesc = "Beat This! small0 ve Silero VAD destekli ritme ve vokale duyarlı geçişler",
        aiModels = AiModelsStrings(
            aiModelsHeader = "Cihaz İçi Yapay Zeka Modelleri (Hugging Face)",
            aiModelsFooter = "Doğrudan Hugging Face üzerinden indirilir, SHA-256 ile doğrulanır ve cihazınızda gizli çalışır.",
            aiModelsStatusVerified = "Doğrulandı",
            aiModelsStatusInstalled = "Kurulu",
            aiModelsStatusNotInstalled = "İndirilmedi",
            aiModelsRevisionPrefix = "rev",
            aiModelsDownload = "İndir",
            aiModelsCheckUpdates = "Güncellemeleri Kontrol Et",
            aiModelsChecking = "Hugging Face kontrol ediliyor…",
            aiModelsAutoUpdateTitle = "Hugging Face'ten otomatik güncelle",
            aiModelsAutoUpdateDesc = "Wi-Fi üzerinde güncel ONNX revizyonlarını kontrol et (24s bekleme)",
            aiModelsAnalyzedCount = { n -> "$n analiz edildi" },
            aiModelsDiscoveryCount = { n -> "$n keşif" },
            aiModelsClapTitle = "CLAP Audio",
            aiModelsClapDesc = "Keşif miksleri için 512-D akustik vektörler ve anlamsal etiket eşleştirme",
            aiModelsClapBadge = "Apache-2.0 · ~34 MB",
            aiModelsBeatThisTitle = "Beat This! small0",
            aiModelsBeatThisDesc = "Kusursuz Automix geçişleri için cihaz içi vuruş ve ölçü başı takibi",
            aiModelsBeatThisBadge = "MIT · ~10 MB",
            aiModelsSileroTitle = "Silero VAD",
            aiModelsSileroDesc = "Geçişlerde vokal çakışmasını önlemek için ses aktivitesi algılama",
            aiModelsSileroBadge = "MIT · ~0,6 MB",
            mixingBeatThisBadge = "Beat This!",
        ),
        skipSilenceDesc = "Oynatma sırasındaki sessiz boşlukları atla",
        sleepTimerFadeOut = "Uyku Zamanlayıcısı Kısılması",
        sleepTimerFadeOutDesc = "Duraklatmadan önceki son saniyelerde sesi yavaşça kıs",
        hdrSpeedAndTiming = "Oynatma Hızı",
        hdrHomeFeed = "Ana Sayfa Akışı",
        footerHomeFeed = "Ana Sayfada hangi rafların görüneceğini ve video kartlarının çerçevesini özelleştir.",
        hideRecents = "Son Çalınanları Gizle",
        hideRecentsDesc = "Ana Sayfadaki Son Çalınanlar raflarını gizle",
        hideTopPicks = "Senin İçin Seçilenleri Gizle",
        hideTopPicksDesc = "Ana Sayfadaki Senin İçin Seçilenler rafını gizle",
        hideHomeMoods = "Ruh Halini Seç'i Gizle",
        hideHomeMoodsDesc = "Ana Sayfadaki ruh hali kartlarını gizle",
        hideHomeVideos = "Ana Sayfa Videolarını Gizle",
        hideHomeVideosDesc = "Ana Sayfa akışından video raflarını gizle",
        squareVideoThumbnails = "Kare Video Kapakları",
        squareVideoThumbnailsDesc = "16:9 video kartlarını 1:1 kare kapak olarak kırp",
        hideLyricsPreview = "Söz Önizlemesini Gizle",
        hideLyricsPreviewDesc = "İlerleme çubuğu üzerindeki tek satır şarkı sözünü gizle",
        blurUnfocusedLyrics = "Odak Dışı Sözleri Bulanıklaştır",
        blurUnfocusedLyricsDesc = "Geçmiş ve gelecek şarkı sözü satırlarını yumuşakça bulanıklaştır",
        wordByWordSync = "Kelime Kelime Eşzamanlama",
        wordByWordSyncDesc = "Uygun olduğunda hece/kelime zamanlı karaoke sözlerini tercih et",
        translateLyricsDesc = "Özgün sözlerin altında çevrilmiş satırı göster",
        translationLanguage = "Çeviri Dili",
        romanizeLyricsDesc = "Japonca, Korece ve Kiril alfabesini Latin harflerine dönüştür",
        globalLyricOffset = "Genel Söz Kaydırma",
        footerAppearanceTheme = "Her tasarım teması kendine özgü bir arayüz düzeni sunar ve Açık, Koyu veya Sistem modunu destekler.",
        hdrDisplayRendering = "Ekran ve İşleme",
        footerDisplayRendering = "Yenileme hızını düşürmek veya Cam Performans Modu GPU kullanımını azaltıp pil ömrünü artırır.",
        refreshRateHigh = "120 Hz Yüksek Yenileme Hızı",
        refreshRateDesc = "Akıcı yüksek yenileme hızlı kaydırma ve animasyonlar",
        hdrStorageCache = "Depolama ve Önbellek",
        downloadedSongs = "İndirilen Şarkılar",
        clearAudioCache = "Ses ve Söz Önbelleğini Temizle",
        clearAudioCacheDesc = "Önbelleğe alınmış ses parçalarını ve şarkı sözlerini temizle",
        pageCacheLabel = "Sayfa Önbelleği",
        cacheLimitLabel = "Önbellek Limiti",
        cacheBreakdownAudio = "Ses Akışı",
        cacheBreakdownArtwork = "Kapak Görselleri",
        cacheBreakdownCanvas = "Hareketli Kapaklar",
        cacheBreakdownTotal = "Toplam Önbellek",
        editLocalMetadata = "Etiketleri Düzenle",
        metadataTitle = "Başlık",
        metadataArtist = "Sanatçı",
        metadataAlbum = "Albüm",
        metadataAlbumArtist = "Albüm Sanatçısı",
        metadataYear = "Yıl",
        metadataGenre = "Tür",
        metadataTrackNumber = "Parça #",
        metadataComment = "Yorum",
        metadataChooseCover = "Kapak Seç",
        metadataRemoveCover = "Kapağı Kaldır",
        metadataSaveSuccess = "Etiketler kaydedildi",
        metadataSaveFailed = "Etiketler kaydedilemedi",
        metadataReadFailed = "Dosya etiketleri okunamadı",
        clearImageCache = "Görsel Önbelleğini Temizle",
        clearImageCacheDesc = "Bellekteki ve diskteki albüm kapaklarını temizle",
        hdrPlayerSystem = "Oynatıcı ve Sistem",
        hideStatusBarPlayer = "Oynatıcıda Durum Çubuğunu Gizle",
        hideStatusBarPlayerDesc = "Şimdi Çalınıyor açıkken tam ekran düzeni kullan",
        hideQualityBadge = "Kalite Rozetini Gizle",
        hideQualityBadgeDesc = "İlerleme çubuğu altındaki ses formatı rozetini gizle",
        stopMusicOnClose = "Kapatılınca Müziği Durdur",
        stopMusicOnCloseDesc = "Uygulama kaydırılarak kapatıldığında oynatmayı durdur",
        showNerdStats = "Teknik İstatistikleri Göster",
        showNerdStatsDesc = "Oynatıcıda canlı kodek, bit hızı, örnekleme ve önbellek kaynağını göster",
        hdrYtmAccount = "YouTube Music Hesabı",
        connectedStatus = "Bağlı",
        ytmSessionActive = "YouTube Music oturumu etkin",
        signInYtmSettingsSubtitle = "Kişisel Ana Sayfa, çalma listeleri ve beğeniler için giriş yap",
        signOutDesc = "Yerel YouTube Music oturum çerezlerini temizle",
        signInYtmTitle = "YouTube Music ile Giriş Yap",
        signInYtmDesc = "Güvenli uygulama içi tarayıcıyla oturum aç",
        hdrAboutUpdates = "Hakkında ve Güncellemeler",
        sonataVersion = "Sonata Sürümü",
        downloadUpdateVersion = { ver -> "Güncellemeyi İndir ($ver)" },
        openReleaseApk = "Sürüm APK indirmesini aç",
        checkForUpdates = "Güncellemeleri Denetle",
        checkingForUpdates = "Güncellemeler Denetleniyor...",
        compareGithubReleases = "Kurulu derlemeyi GitHub Releases ile karşılaştır",
        footerStreamingQuality = "Yüksek akış düzeyleri uygunsa Opus 251 / AAC 320 kbps'yi önceliklendirir.",
        hdrOrderedHighestToSmallest = "En Yüksekten En Küçüğe Sıralı",
        footerDownloadQuality = "Ortalama boyut ~3,5 dakikalık standart parçayı baz alır. Gerçek boyut süre ve kodeğe göre değişir.",
        qualityLossless = "Kayıpsız",
        qualityHigh = "Yüksek",
        qualityMedium = "Orta",
        qualityLow = "Düşük",
        qualityLosslessDetail = "Kayıpsız / Azami",
        qualityHighDetail = "Yüksek (256–320 kbps)",
        qualityMediumDetail = "Orta (128 kbps)",
        qualityLowDetail = "Veri Tasarrufu (64 kbps)",
        qualityLosslessDesc = "Kullanılabilir en yüksek bit hızlı akış (eklenti desteği ile)",
        qualityHighDesc = "Kalite ve hızlı başlangıç arasında en iyi denge",
        qualityMediumDesc = "Standart yayın bit hızı",
        qualityLowDesc = "En düşük mobil veri tüketimi",
        dlHighest = "En Yüksek",
        dlHigh = "Yüksek",
        dlStandard = "Standart",
        dlLow = "Veri Tasarrufu",
        themeBasicDesc = "Monokrom editoryal tasarım",
        backdropMesh = "Kapak Ağı (Mesh)",
        backdropWaves = "Ortam Dalgaları",
        backdropBlurred = "Bulanık Kapak",
        backdropMeshDesc = "Albüm kapağından üretilen zengin renk ağı",
        backdropWavesDesc = "Yumuşak hareketli ortam paleti geçişi",
        backdropBlurredDesc = "Tam ekran yumuşak bulanıklaştırılmış kapak",
        loudnessNormalization = "Ses Seviyesi Eşitleme",
        loudnessNormalizationDesc = "Parçalar arasında algılanan ses düzeyini dengede tut",
        normModeOff = "Kapalı",
        normModeOffDesc = "Kazanç ayarı olmadan bit-şeffaf oynatma",
        normModeReplayGainTrack = "ReplayGain (Parça)",
        normModeReplayGainTrackDesc = "Parça ses düzeyini dengelemek için parça ReplayGain etiketlerini kullan",
        normModeReplayGainAlbum = "ReplayGain (Albüm)",
        normModeReplayGainAlbumDesc = "Albümdeki parçalar arasındaki göreceli ses dinamiklerini koru",
        normModeDynamic = "Dinamik (-14 LUFS)",
        normModeDynamicDesc = "-14 LUFS hedefli gerçek zamanlı uyarlanabilir RMS dengeleme",
        equalizerTitle = "10 Bantlı Ekolayzer",
        eqPresetFlat = "Düz",
        eqPresetHarman = "Harman",
        eqPresetBassBoost = "Bas Güçlendirme",
        eqPresetDeepSub = "Derin Sub",
        eqPresetVocal = "Vokal",
        eqPresetAcoustic = "Akustik",
        eqPresetElectronic = "Elektronik",
        eqPresetRock = "Rock",
        eqPresetClassical = "Klasik",
        eqPresetLateNight = "Gece Modu",
        eqPresetTrebleSparkle = "Tiz Parlaklık",
        eqPresetPodcast = "Podcast",
        eqPresetCustom = "Özel",
        storageFreeOf = { free, total -> "$total içinde $free boş" },
    ),
    discord = DiscordStrings(
        catDiscord = "Discord Rich Presence",
        discordSummary = "Mobil Discord RPC ve dinleme durumu",
        hdrDiscordAccount = "Discord Hesabı",
        hdrDiscordPresence = "Görünüm Seçenekleri",
        discordSignInTitle = "Discord ile Giriş Yap",
        discordSignInSubtitle = "Dinliyor durumunu paylaşmak için Discord'da oturum açın",
        discordSignInCompleting = "Giriş tamamlanıyor...",
        discordSignInVerifying = "Discord oturumu doğrulanıyor...",
        discordSignInVerifyFailed = "Discord oturumu doğrulanamadı. Tekrar kontrol etmek için Yeniden Dene'ye dokunun.",
        discordTokenTab = "Token",
        discordWebTab = "Web",
        discordManualTokenTitle = "Discord Token ile Giriş Yap",
        discordManualTokenHint = "WebView kullanmadan Rich Presence bağlamak için Discord hesap token'ınızı yapıştırın.",
        discordManualTokenLabel = "Discord Token",
        discordManualTokenInvalid = "Geçersiz veya süresi dolmuş Discord token'ı.",
        discordSignInAction = "Discord ile Giriş Yap",
        discordSignInActionDesc = "Mobil Rich Presence için Discord hesabınızı bağlayın",
        discordSignOutAction = "Discord Çıkışı Yap",
        discordSignOutDesc = "Yerel Discord oturumunu temizle ve Rich Presence'ı durdur",
        discordConsentTitle = "Discord Rich Presence Bilgilendirmesi",
        discordConsentBody = "Sonata, bilgisayar gerekmeden mobilde Dinliyor durumunuzu gösterebilmek için Discord oturumunuzla doğrudan Discord Gateway'e bağlanır.\n\nDiscord oturum bilginiz yalnızca bu cihazda yerel olarak saklanır, ayar yedeklerine dahil edilmez ve Discord dışında hiçbir yere gönderilmez veya günlüğe yazılmaz.",
        discordConsentContinue = "Anladım, Devam Et",
        discordEnableRpc = "Discord Rich Presence'ı Etkinleştir",
        discordEnableRpcDesc = "Şu anda çalan parçaları Discord profilinizde yayınlayın",
        discordActivityType = "Etkinlik Türü",
        discordActivityListening = "Dinliyor",
        discordActivityPlaying = "Oynuyor",
        discordActivityWatching = "İzliyor",
        discordActivityCompeting = "Yarışıyor",
        discordShowTimestamps = "İlerleme Zaman Damgalarını Göster",
        discordShowTimestampsDesc = "Oynatma hızına göre ayarlanmış şarkı ilerlemesini göster",
        discordShowArtwork = "Parça Kapağını Göster",
        discordShowArtworkDesc = "Albüm kapaklarını Discord harici varlıkları üzerinden ilet",
        discordShowButtons = "Dinle Düğmesini Göster",
        discordShowButtonsDesc = "Etkinlik kartında Sonata'da Dinle düğmesini göster",
        discordSimpleSummaryTitle = "Kapak, Şarkı Adı ve Sanatçı",
        discordSimpleSummaryDesc = "Dinliyor durumu, kapak, şarkı adı, sanatçı ve kapatılamayan \"Listen on <Platform>\" + \"Get Sonata\" düğmeleri her zaman gösterilir.",
        discordStatusLabel = "Bağlantı Durumu",
        discordStatusConnected = "Bağlı",
        discordStatusConnectedAs = { user -> "$user olarak bağlı" },
        discordStatusConnecting = "Discord Gateway'e bağlanılıyor...",
        discordStatusReconnecting = "Discord'a yeniden bağlanılıyor...",
        discordStatusDisconnected = "Bağlı değil",
        discordStatusAuthFailed = "Oturum süresi doldu veya reddedildi — tekrar giriş yapın",
        discordStatusConnectionFailed = "Bağlantı başarısız",
        discordStatusError = { err -> "Bağlantı hatası: $err" },
        discordReconnect = "Gateway'e Yeniden Bağlan",
        discordWebViewRendererGoneTitle = "Discord oturum açma sayfası sistem tarafından durduruldu",
        discordWebViewRendererGoneBody = "Discord oturum açma sayfasını yeniden yüklemek için Yeniden Dene'ye dokunun.",
        discordWebViewUnavailableTitle = "Bu cihazda WebView kullanılamıyor",
        discordWebViewUnavailableBody = "Sistem WebView sağlayıcısı yüklenemedi. Tekrar deneyin veya Android System WebView'i güncelleyin.",
        discordWebViewLoadErrorTitle = "Discord yüklenemedi",
        discordWebViewLoadErrorBody = "İnternet bağlantınızı, VPN veya Özel DNS ayarınızı kontrol edip tekrar deneyin.",
    ),
    eq = EqStrings(
        eqCustomPresets = "Özel Ön Ayarlar",
        eqSavePreset = "Ön Ayarı Kaydet",
        eqSavePresetTitle = "Ekolayzer Ön Ayarını Kaydet",
        eqPresetNamePlaceholder = "Ön ayar adı",
        eqPresetNameHint = "En fazla 48 karakter; yerleşik ön ayar adları kullanılamaz.",
        eqPresetNameReservedError = "Bu ad yerleşik bir ön ayar için ayrılmıştır.",
        eqPresetNameTooLongError = "Ön ayar adı en fazla 48 karakter olmalıdır.",
        eqDeletePreset = "Ön ayarı sil",
        eqAutoPerDevice = "Cihaza Göre Otomatik EQ",
        eqAutoPerDeviceDesc = "Çıkış cihazı değiştiğinde ekolayzer ön ayarını otomatik değiştir",
        eqActiveOutputDevice = "Etkin Çıkış Cihazı",
        eqDeviceBindingAction = "Cihaz Ön Ayarı",
        eqDeviceNoPreset = "Ön ayar yok (mevcut korunsun)",
        eqSavedDeviceBindings = "Kayıtlı Cihaz Eşleşmeleri",
        eqUnbindDevice = "Cihaz eşleşmesini kaldır",
        eqDeviceKindBluetooth = "Bluetooth",
        eqDeviceKindUsb = "USB",
        eqDeviceKindWired = "Kablolu",
        eqDeviceKindSpeaker = "Hoparlör",
        eqDeviceKindOther = "Ses Çıkışı",
        eqDeviceLabelBluetoothAudio = "Bluetooth Ses",
        eqDeviceLabelUsbAudio = "USB Ses",
        eqDeviceLabelWiredHeadphones = "Kablolu Kulaklık",
        eqStudioTitle = "Stüdyo Ekolayzer",
        eqOpenStudio = "Ekolayzer Stüdyosunu Aç",
        eqTabGraphic = "Grafik",
        eqTabParametric = "Parametrik",
        eqTabToneStage = "Ton & Sahne",
        eqBypassAb = "A/B",
        eqBypassed = "Baypas",
        eqActive = "Etkin",
        eqPreamp = "Ön Yükseltme",
        eqAutoHeadroom = "Otomatik Tepe Payı",
        eqSoftLimiter = "Yumuşak Sınırlayıcı",
        eqReset = "Sıfırla",
        eqImportAutoEq = "AutoEQ İçe Aktar (.txt)",
        eqImportAutoEqSuccess = "AutoEQ profili uygulandı",
        eqImportAutoEqError = "Dosyada geçerli EqualizerAPO filtresi bulunamadı",
        eqFilterType = "Filtre",
        eqFilterPeaking = "Tepe (PK)",
        eqFilterLowShelf = "Alt Raf (LS)",
        eqFilterHighShelf = "Üst Raf (HS)",
        eqFilterLowPass = "Alçak Geçiren (LP)",
        eqFilterHighPass = "Yüksek Geçiren (HP)",
        eqFrequency = "Frekans",
        eqGain = "Kazanç",
        eqQualityQ = "Q Faktörü",
        eqBandEnabled = "Bant Etkin",
        eqBassTone = "Bas Rafı",
        eqTrebleTone = "Tiz Rafı",
        eqStereoBalance = "Sol / Sağ Denge",
        eqStereoWidth = "Stereo Genişlik",
        eqHeadphoneCrossfeed = "Kulaklık Çapraz Besleme",
        eqBalanceLeft = "Sol",
        eqBalanceCenter = "Orta",
        eqBalanceRight = "Sağ",
    ),
    smartSync = SmartSyncStrings(
        hdrSmartOfflineSync = "Akıllı Çevrimdışı Senkronizasyon",
        footerSmartOfflineSync = "Sabitlenen listeleri ve Beğenilen Şarkıları belirlenen depolama sınırı içinde otomatik olarak önbelleğe alır. Mevcut indirmeler asla silinmez.",
        smartOfflineSync = "Akıllı Çevrimdışı Senkronizasyon",
        smartOfflineSyncDesc = "Seçili kitaplık kaynaklarını otomatik olarak çevrimdışı tut",
        smartSyncPinnedPlaylists = "Sabitlenen listeleri eşitle",
        smartSyncPinnedPlaylistsDesc = "Sabitlenen çalma listeleri ve albümlerdeki parçaları indir",
        smartSyncLikedSongs = "Beğenilen Şarkıları eşitle",
        smartSyncLikedSongsDesc = "YouTube Music Beğenilen Şarkıları çevrimdışı tut",
        smartSyncWifiOnly = "Yalnızca Wi-Fi ile eşitle",
        smartSyncWifiOnlyDesc = "Tarifeli mobil ağlarda arka plan eşitlemesini duraklat",
        smartSyncPersonalMixes = "Kişisel Karışımlar",
        smartSyncPersonalMixesDesc = "Oluşturulan karışımları çevrimdışı tut ve eski dönen parçaları temizle",
        smartSyncRequireCharging = "Yalnızca şarjdayken",
        smartSyncRequireChargingDesc = "Eşitleme için cihazın şarja takılmasını bekle",
        backgroundChargingAnalysis = "Şarjda sessiz analiz",
        backgroundChargingAnalysisDesc = "Cihaz boştayken ve şarjdayken yerel parçaları çevrimdışı analiz et",
        smartSyncStorageLimit = "Depolama sınırı",
        smartSyncIntervalLabel = "Eşitleme aralığı",
        smartSyncIntervalHoursChip = { h -> "${h} sa" },
        smartSyncStorageUsage = { used, limitGb -> "$used / $limitGb GB" },
        smartSyncNow = "Şimdi eşitle",
        smartSyncCancel = "Eşitlemeyi iptal et",
        smartSyncRunning = { done, total -> if (total > 0) "Eşitleniyor $done / $total…" else "Eşitleme hazırlanıyor…" },
        smartSyncUpToDate = "Güncel",
        smartSyncPausedWifi = "Tarifeli ağda duraklatıldı",
        smartSyncLimitReached = { limitGb -> "$limitGb GB sınırına ulaşıldı" },
        smartSyncNoSources = "En az bir kaynak seçin",
        smartSyncFailed = "Eşitleme başarısız",
        smartSyncCompleted = { count -> "$count parça eşitlendi" },
    ),
    servers = TurkishServerStrings,
    themes = TurkishThemeOverhaulStrings,
    lyricShare = TurkishLyricShareStrings,
    audioOutput = TurkishAudioOutputStrings,
    onboarding = TurkishOnboardingStrings,
    fontPicker = TurkishFontPickerStrings,
    overhaulExtra = TurkishOverhaulExtraStrings,
    settingsV2 = TurkishSettingsV2Strings,
    widget = TurkishWidgetStrings,
    accountArtists = TurkishAccountArtistsStrings,
    lyricsProvider = TurkishLyricsProviderStrings,
    providerAuth = TurkishProviderAuthAndDownloadStrings,
)

val RussianSonataStrings = SonataStrings(
    common = CommonStrings(
        tabHome = "Главная",
        tabExplore = "Обзор",
        tabRadio = "Микс",
        tabLibrary = "Медиатека",
        tabSearch = "Поиск",
        play = "Слушать",
        pause = "Пауза",
        shuffle = "Перемешать",
        radio = "Радио",
        save = "Сохранить",
        saved = "Сохранено",
        download = "Скачать",
        downloaded = "Скачано",
        share = "Поделиться",
        close = "Закрыть",
        cancel = "Отмена",
        back = "Назад",
        clear = "Очистить",
        done = "Готово",
        retry = "Повторить",
        refresh = "Обновить",
        seeAll = "Показать все",
        signIn = "Войти",
        signOut = "Выйти",
        account = "Аккаунт",
        remove = "Удалить",
        create = "Создать",
        ok = "ОК",
        reset = "Сброс",
        off = "Выкл",
        homeHeading = "Главная",
        exploreHeading = "Обзор",
        radioHeading = "Микс",
        libraryHeading = "Медиатека",
        searchPlaceholder = "Поиск песен, исполнителей, альбомов...",
        notSignedInStatus = "Вход не выполнен",
        playSongsToBuildHistory = "Прослушанные треки появятся здесь",
        noDownloadsYet = "Нет скачанных треков",
        noDownloadsHint = "Скачивайте треки или плейлисты для офлайн-прослушивания",
        playAll = "Слушать все",
        downloadAll = "Скачать все",
        removeDownload = "Удалить загрузку",
        removeAllDownloads = "Удалить все загрузки",
        removePlaylistDownloads = "Удалить загрузки плейлиста",
        removedPlaylistDownloads = { n ->
            if (n == 0) "Офлайн-синхронизация плейлиста отключена" else "Загрузка плейлиста удалена (удалено треков: $n)"
        },
        topSongs = "Популярные треки",
        releases = "Релизы",
        fansMightLike = "Похожие исполнители",
        aboutArtist = "Об исполнителе",
        subscribe = "Подписаться",
        subscribed = "Вы подписаны",
        addedArtistToast = { name -> "Подписка на $name" },
        removedArtistToast = { name -> "Удалено: $name" },
        emptyCollection = "Треки не найдены",
        newPlaylist = "Новый плейлист",
        createPlaylist = "Создать плейлист",
        editPlaylist = "Изменить плейлист",
        deletePlaylist = "Удалить плейлист",
        deletePlaylistConfirmTitle = "Удалить плейлист?",
        deletePlaylistConfirmMessage = { name -> "Удалить «$name» из аккаунта и медиатеки навсегда?" },
        deleteAction = "Удалить",
        playlistDeletedStatus = { name -> "Удалено: «$name»" },
        failedDeletePlaylist = "Не удалось удалить плейлист",
        playlistName = "Название плейлиста",
        playlistDescription = "Описание (необязательно)",
        playlistPrivacy = "Приватность",
        privacyKeep = "Не менять",
        privacyPrivate = "Личный",
        privacyUnlisted = "По ссылке",
        privacyPublic = "Открытый",
        changeCover = "Сменить обложку",
        coverSelected = "Новая обложка выбрана",
        saving = "Сохранение...",
        editPlaylistHint = "Изменения синхронизируются с вашим аккаунтом YouTube Music.",
        updateAvailable = "Доступно обновление",
        downloadNow = "Скачать сейчас",
        installNow = "Установить",
        later = "Позже",
        downloadingApk = "Загрузка APK...",
        offlineLibrary = "Офлайн-медиатека",
        offlinePlaylist = "Офлайн-плейлист",
        artistDefault = "Исполнитель",
        unknownArtist = "Неизвестный исполнитель",
        unknownAlbum = "Неизвестный альбом",
        variousArtists = "Разные исполнители",
        unknownTrack = "Неизвестный трек",
        badgeLocal = "Локально",
        nothingToUpdate = "Нечего обновлять",
        signInToEditPlaylists = "Войдите в YouTube Music, чтобы редактировать плейлисты",
        selectAtLeastOnePlaylist = "Выберите хотя бы один плейлист",
        playlistNameEmpty = "Название плейлиста не может быть пустым",
        noProviderMatchFound = "Некоторые треки недоступны в выбранном музыкальном сервисе.",
        failedUpdatePlaylist = "Не удалось обновить плейлист",
        failedCreatePlaylist = "Не удалось создать плейлист",
        failedUploadCover = "Не удалось загрузить обложку плейлиста",
        updatedPlaylistAndCover = "Плейлист и обложка обновлены",
        updatedPlaylistCover = "Обложка плейлиста обновлена",
        updatedPlaylist = "Плейлист обновлён",
        addingToPlaylistStatus = "Добавление в плейлист...",
        creatingPlaylistStatus = { name -> "Создание «$name»..." },
        createdPlaylistStatus = { name -> "Создан плейлист «$name»" },
        addedSingleTrackToPlaylists = { title, count -> "Трек «$title» добавлен в $count плейлист(а/ов)" },
        addedTracksToPlaylistsCount = { tracks, playlists -> "Добавлено треков: $tracks, плейлистов: $playlists" },
        addedToSomePlaylists = { ok, total -> "Добавлено в $ok из $total плейлистов" },
        alreadyInPlaylist = "Уже в этом плейлисте",
        alreadyAddedBadge = "Уже добавлено",
        couldNotAddToPlaylist = "Не удалось добавить в плейлист",
        removedFromPlaylistStatus = "Удалено из плейлиста",
        couldNotRemoveFromPlaylist = "Не удалось удалить из плейлиста",
        noTracksInCollection = { title -> "В «$title» треки не найдены" },
        loadingNamedStatus = { title -> "Загрузка: $title..." },
        openingNamedStatus = { title -> "Открытие: $title..." },
        tracksInCollectionStatus = { count, title -> "$count треков в «$title»" },
        offlineSongsCount = { count -> "$count офлайн-треков" },
        offlinePlaylistSongsCount = { count -> "$count треков офлайн-плейлиста" },
        downloadedSongsCount = { count -> "$count скачанных треков" },
        pinned = "Закреплённые",
        pinToLibrary = "Закрепить",
        unpinFromLibrary = "Открепить",
        addToLibrary = "Добавить в медиатеку",
        removeFromLibrary = "Удалить из медиатеки",
        pinnedStatus = { title -> "Закреплено: «$title»" },
        unpinnedStatus = { title -> "Откреплено: «$title»" },
        addedToLibraryStatus = { title -> "Добавлено в медиатеку: «$title»" },
        removedFromLibraryStatus = { title -> "Удалено из медиатеки: «$title»" },
        removeFromLastPlayed = "Удалить из недавних",
        playing = "Воспроизводится",
        paused = "На паузе",
        trackOptions = "Параметры трека",
        clearSearch = "Очистить поиск",
        selectedTracks = "Выбранные треки",
        saveToPlaylists = "Сохранить в плейлисты",
        selected = "Выбрано",
        couldNotReadImage = "Не удалось прочитать выбранное изображение",
        savedImageToGallery = "Изображение сохранено в Pictures/Sonata",
        failedToSaveImage = "Не удалось сохранить изображение",
        showLess = "Свернуть",
        showMore = "Ещё",
        shareArtist = "Поделиться исполнителем",
        playPopularTracks = "Слушать популярные треки",
        playSample = "Воспроизвести отрывок",
        following = "В подписках",
        follow = "Подписаться",
        activeDownloadsHeader = { n -> "АКТИВНЫЕ ЗАГРУЗКИ ($n)" },
        cancelDownload = "Отменить загрузку",
        deleteDownload = "Удалить загрузку",
        wifiOnlyChip = { on -> if (on) "Wi-Fi: Вкл" else "Wi-Fi: Выкл" },
        tracksCountWithDuration = { count, mins ->
            val mod100 = count % 100
            val mod10 = count % 10
            val word = when {
                mod100 in 11..14 -> "треков"
                mod10 == 1 -> "трек"
                mod10 in 2..4 -> "трека"
                else -> "треков"
            }
            val countLabel = "$count $word"
            if (mins > 0L) "$countLabel, $mins мин" else countLabel
        },
        shareTrackCountBadge = { count ->
            val mod100 = count % 100
            val mod10 = count % 10
            val word = when {
                mod100 in 11..14 -> "ТРЕКОВ"
                mod10 == 1 -> "ТРЕК"
                mod10 in 2..4 -> "ТРЕКА"
                else -> "ТРЕКОВ"
            }
            "$count $word"
        },
        shareEyebrowSong = "ТРЕК",
        shareEyebrowAlbum = "АЛЬБОМ",
        shareEyebrowPlaylist = "ПЛЕЙЛИСТ",
        shareEyebrowArtist = "ИСПОЛНИТЕЛЬ",
        ytmWebViewRendererGoneTitle = "Страница входа была остановлена системой",
        ytmWebViewRendererGoneBody = "Нажмите «Повторить», чтобы продолжить вход.",
        ytmWebViewUnavailableTitle = "WebView недоступен",
        ytmWebViewUnavailableBody = "Не удалось загрузить системный WebView. Повторите попытку или обновите Android System WebView.",
        updateSignatureMismatch = "Подпись загруженного APK не совпадает с установленным приложением",
        quickToggleGlass = "Стекло",
        quickToggleMotionArt = "Живые обложки",
        quickToggleLight = "Basic Светлая",
        quickToggleDark = "Basic Тёмная",
        quickToggleAuto = "Авто",
        translationLangName = { code ->
            when (code.lowercase(Locale.ROOT)) {
                "auto" -> "Авто (язык приложения)"
                "en" -> "Английский"
                "tr" -> "Турецкий"
                "ru" -> "Русский"
                "es" -> "Испанский"
                "ja" -> "Японский"
                "ko" -> "Корейский"
                "de" -> "Немецкий"
                else -> code.uppercase(Locale.ROOT)
            }
        },
        importPlaylist = "Импорт плейлиста (M3U8 / JSON)",
        exportM3u8 = "Экспорт M3U8",
        exportJson = "Экспорт JSON",
        removeDuplicates = "Удалить дубликаты",
        playlistExported = { name, format -> "Экспортирован плейлист «$name» ($format)" },
        playlistExportFailed = { err ->
            if (err.isBlank()) "Не удалось экспортировать плейлист" else "Ошибка экспорта: $err"
        },
        playlistImported = { name, count ->
            val mod100 = count % 100
            val mod10 = count % 10
            val trackWord = when {
                mod100 in 11..14 -> "треков"
                mod10 == 1 -> "трек"
                mod10 in 2..4 -> "трека"
                else -> "треков"
            }
            "Импортирован плейлист «$name» ($count $trackWord)"
        },
        playlistImportFailed = { err ->
            if (err.isBlank()) "Не удалось импортировать плейлист" else "Ошибка импорта: $err"
        },
        playlistImportTooLarge = "Файл плейлиста превышает ограничение 16 МиБ",
        playlistDedupRemoved = { count ->
            val mod100 = count % 100
            val mod10 = count % 10
            val word = when {
                mod100 in 11..14 -> "дубликатов"
                mod10 == 1 -> "дубликат"
                mod10 in 2..4 -> "дубликата"
                else -> "дубликатов"
            }
            "Удалено: $count $word"
        },
        playlistDedupNone = "Дубликаты треков не найдены",
        playlistDedupPersonalOnly = "Удаление дубликатов доступно только для личных плейлистов",
        importedPlaylistDefaultName = "Импортированный плейлист",
    ),
    feed = FeedStrings(
        topPicksForYou = "Рекомендации для вас",
        lastPlayed = "Недавно прослушанные",
        quickPicks = "Быстрый выбор",
        recentSearches = "Недавние запросы",
        listeningHistory = "История",
        downloads = "Загрузки",
        playlists = "Плейлисты",
        likedSongs = "Понравившиеся",
        dislikedSongs = "Непонравившиеся",
        dislikedSongsSubtitle = "Скрыты из рекомендаций",
        dislikedSongsEmpty = "Пока нет непонравившихся треков",
        reorderSongs = "Изменить порядок",
        doneReordering = "Готово",
        reorderHint = "Перетаскивайте или используйте стрелки",
        moveUp = "Переместить вверх",
        moveDown = "Переместить вниз",
        albums = "Альбомы",
        artists = "Исполнители",
        songs = "Песни",
        samples = "Фрагменты",
        videos = "Видео",
        signInBannerTitle = "Войдите в YouTube Music",
        signInBannerSubtitle = "Синхронизируйте плейлисты, лайки и Extreme-качество звука",
        recentSearchesSubtitle = "Недавние запросы",
        quickControls = "Быстрые настройки",
        refreshHomeMixes = "Обновить Главную и миксы",
        curatedForYou = "ПОДОБРАНО ДЛЯ ВАС",
        discoveryStation = "Станция открытий",
        myStation = "Моя станция",
        userStationSuffix = { name -> "Станция: $name" },
        artistMixDefaultTitle = "Микс избранного",
        artistMixFeaturing = { artist -> "С участием $artist" },
        artistMixDefaultSubtitle = "Персональный микс артистов",
        newReleaseEyebrow = "НОВЫЙ РЕЛИЗ",
        featuredPlaylistEyebrow = "ПЛЕЙЛИСТ ДНЯ",
        featuredChartEyebrow = "ХИТ-ПАРАД",
        updatedPlaylistEyebrow = "ОБНОВЛЁННЫЙ ПЛЕЙЛИСТ",
        findYourMood = "Настроение",
        yourPlaylists = "Ваши плейлисты",
        playlistLabel = "Плейлист",
        albumLabel = "Альбом",
        singleLabel = "Сингл",
        trackLabel = "Трек",
        radioMixEyebrow = "РАДИО-МИКС",
        featuredMixes = "Избранные миксы",
        featuredStation = "Рекомендуемая станция",
        artistAndTrackStations = "Станции по артистам и трекам",
        moodAndGenreStations = "Станции по настроению и жанрам",
        artistRadioTitle = { artist -> "Радио $artist" },
        basedOnTrack = { title -> "На основе: $title" },
        trendingViralHits = "В тренде и хиты",
        recentlyPlayedFallback = "Недавние треки",
        allMoodsAndGenres = "Настроения и жанры",
        forgottenFavorites = "Забытое любимое",
        recommendedAlbums = "Рекомендуемые альбомы",
        newReleases = "Новые релизы",
        trending = "В тренде",
        charts = "Чарты",
        similarArtists = "Похожие исполнители",
        fromYourLibrary = "Из вашей медиатеки",
        mixedForYou = "Микс для вас",
        shelfSignatureMixes = "Фирменные миксы",
        fanCount = { n -> "Поклонники — $n" },
        topArtists = "Популярные исполнители",
        mostPlayedArtists = "Самые прослушиваемые исполнители",
        topAlbums = "Популярные альбомы",
        topPlaylists = "Популярные плейлисты",
        mostStreamed = "Самые прослушиваемые",
        popular = "Популярное",
        yourMix = "Ваш микс",
        mixesAndStations = "Миксы и станции",
        deezerCurated = "Подборки Deezer",
        qobuzCurated = "Подборки Qobuz",
        idealDiscography = "Идеальная дискография",
        pressAwards = "Награды прессы",
        freshPlaylists = "Новые плейлисты",
        editorsPicks = "Выбор редакции",
        trendingPlaylists = "Плейлисты в тренде",
        madeForYou = "Для вас",
        featuredAlbums = "Избранные альбомы",
        genrePlaylists = "Плейлисты по жанрам",
        deezerStations = "Станции Deezer",
        moodAndThemeMixes = "Миксы по настроению и темам",
        qobuzEditorialStations = "Станции редакции Qobuz",
        curatedMixes = "Подборки миксов",
        recommendedForYou = "Рекомендовано для вас",
        dailyDiscovery = "Открытия дня",
        staffPicks = "Выбор редакции",
        essentialAlbums = "Главные альбомы",
        radioStations = "Радиостанции",
        topWorldwide = "Мировой топ",
        infinitePersonalizedMix = "Бесконечный личный микс",
        deezerMix = "Микс Deezer",
        shelfYourMixes = "Ваши миксы",
        shelfMoodMixes = "Миксы по настроению",
        musicVideos = "Музыкальные клипы",
        moodRelax = "Отдых",
        moodWorkout = "Тренировка",
        moodEnergize = "Энергия",
        moodFocus = "Фокус",
        moodCommute = "В дороге",
        moodParty = "Вечеринка",
        moodSleep = "Сон",
        moodFeelGood = "Хорошее настроение",
        moodRomance = "Романтика",
        moodSad = "Грусть",
        moodChill = "Спокойствие",
        moodPodcasts = "Подкасты",
        featuredPlaylistsForYou = "Рекомендованные плейлисты",
        fromTheCommunity = "От сообщества",
        singlesAndEps = "Синглы и EP",
        singles = "Синглы",
        newReleasesForYou = "Новые релизы для вас",
        coversAndRemixes = "Каверы и ремиксы",
        livePerformances = "Живые выступления",
        featuredOn = "Встречается в",
        latestRelease = "Последний релиз",
        albumsAndSingles = "Альбомы и синглы",
        similarToPrefix = { x -> "Похожее на $x" },
        moreFromPrefix = { x -> "Ещё от $x" },
        becauseYouListenedToPrefix = { x -> "Потому что вы слушали $x" },
        recentlyPlayedSubtitle = "Недавно прослушанное",
        personalizedShelvesCount = { n -> "$n персональных полок" },
        searchingQueryStatus = { q -> "Поиск «$q»..." },
        noSearchResults = "Ничего не найдено",
        searchResultsHeader = { q -> "Поиск: $q" },
        songsFoundCount = { n -> "Найдено треков: $n" },
        songsFoundYtmJioCount = { n -> "Найдено треков: $n (YTM + JioSaavn)" },
        songsFoundJioCount = { n -> "Найдено треков: $n (JioSaavn)" },
        searchErrorStatus = { msg -> "Ошибка поиска: $msg" },
        homeErrorStatus = { msg -> "Ошибка главной: $msg" },
        artistErrorStatus = { msg -> "Ошибка страницы артиста: $msg" },
        collectionErrorStatus = { msg -> "Ошибка коллекции: $msg" },
        personalizedStationEyebrow = "ПЕРСОНАЛЬНАЯ СТАНЦИЯ",
        sonataListenerPlaceholder = "СЛУШАТЕЛЬ SONATA",
        yourListeningExperienceEyebrow = "ВАШ МУЗЫКАЛЬНЫЙ ОПЫТ",
        memberSinceEyebrow = "УЧАСТНИК\nС",
    ),
    player = PlayerStrings(
        audioPipeline = "Аудиотракт",
        audioPipelineSubtitle = "Кодек и битность",
        autoplay = "Бесконечный поток",
        autoplayOn = "Бесконечное воспроизведение включено",
        autoplayOff = "Бесконечное воспроизведение выключено",
        repeatOff = "Повтор выключен",
        repeatAll = "Повторять плейлист",
        repeatOne = "Повторять трек",
        loadingYoutubeMusic = "Загрузка YouTube Music...",
        startingRadio = "Запуск бесконечного радио...",
        radioUnavailable = "Не удалось запустить радио",
        startingPersonalMix = "Запуск личного микса...",
        startingDiscoveryMix = "Запуск микса открытий...",
        sleepTimerPaused = "Таймер сна поставил паузу",
        resolving = "Поиск потока...",
        offlineLabel = "Офлайн",
        liveStream = "Прямой эфир",
        noTrackPlaying = "Ничего не играет",
        playingTrackStatus = { title -> "Воспроизведение: $title" },
        playingTrackOfflineStatus = { title -> "Офлайн: $title" },
        resolvingTrackStatus = { title -> "Загрузка: $title..." },
        addedToPlayNextStatus = { n -> "Добавлено $n треков далее" },
        addedToQueueStatus = { n -> "Добавлено $n треков в очередь" },
        playingNextStatus = { title -> "Следующий: $title" },
        addedTrackToQueueStatus = { title -> "В очереди: $title" },
        mediaCacheClearedStatus = "Кэш аудио и текстов очищен",
        imageCacheClearedStatus = "Кэш обложек очищен",
        updateCheckFailed = "Ошибка проверки обновлений",
        offlinePlaybackError = { msg -> "Ошибка офлайн-воспроизведения: $msg" },
        lyrics = "Текст песни",
        queue = "Очередь",
        upNext = "Далее",
        loadingLyrics = "Загрузка текста...",
        noLyricsAvailable = "Текст песни недоступен",
        favorite = "Избранное",
        options = "Опции",
        previous = "Предыдущий",
        next = "Следующий",
        tracksCount = { n -> "$n треков" },
        savedCount = { n -> "$n сохранено" },
        wordSynced = "По словам",
        syncedLabel = "Синхронизированный",
        unavailableLabel = "Недоступно",
        lyricsTiming = "Сдвиг синхронизации",
        syncLyrics = "Синхр.",
        translateLyrics = "Перевод текста",
        romanizeLyrics = "Транслитерация",
        sourceLabel = { src -> "Источник: $src" },
        playNext = "Слушать далее",
        addToQueue = "Добавить в очередь",
        addToPlaylist = "В плейлист",
        removeFromPlaylist = "Удалить из плейлиста",
        startRadio = "Включить радио",
        goToArtist = "К исполнителю",
        songInfo = "О треке",
        like = "Нравится",
        unlike = "Убрать лайк",
        dislike = "Не нравится",
        undislike = "Убрать дизлайк",
        dislikedTrackStatus = { title -> "Не нравится: $title" },
        removedDislikeTrackStatus = { title -> "Дизлайк убран: $title" },
        downloadNotifChannelName = "Офлайн-загрузки",
        downloadNotifTitle = { total ->
            val mod100 = total % 100
            val mod10 = total % 10
            val word = when {
                mod100 in 11..14 -> "треков"
                mod10 == 1 -> "трека"
                else -> "треков"
            }
            "Загрузка $total $word"
        },
        downloadNotifProgress = { completed, total, remaining ->
            "$completed / $total завершено · осталось $remaining"
        },
        downloadNotifCompleteTitle = "Загрузки завершены",
        downloadNotifCompleteBody = { total -> "Скачано: $total / $total" },
        downloadNotifWaitingWifi = "Ожидание Wi-Fi…",
        downloadNotifWaitingNetwork = "Ожидание сети…",
        playCollection = "Слушать",
        shufflePlay = "Перемешать",
        openAlbum = "Открыть альбом",
        openPlaylist = "Открыть плейлист",
        sleepTimer = "Таймер сна",
        sleepOff = "Выкл",
        sleepEndOfTrack = "После трека",
        sleepMinutesRemaining = { m -> "Осталось $m мин" },
        audioControls = "Управление звуком",
        playbackSpeed = "Скорость",
        skipSilence = "Пропуск тишины",
        shareCardTitle = "Поделиться",
        copyLink = "Копировать ссылку",
        shareMore = "Ещё",
        audioPipelineCodec = "Кодек",
        audioPipelineBitrate = "Битрейт",
        audioPipelineSampleRate = "Частота",
        audioPipelineOutput = "Вывод",
        audioPipelineSource = "Источник",
        audioPipelineBitTransparent = "Прямой вывод (без ресемплинга и DSP)",
        wifiOnlyDownloadBlocked = "Для загрузки требуется Wi-Fi (включён режим только по Wi-Fi)",
        alreadyDownloadedNamed = { title -> "Уже скачано: $title" },
        alreadyDownloadedShort = "Уже скачано",
        downloadingNamed = { title -> "Загрузка: $title..." },
        downloadFailedStreamUnavailable = "Ошибка загрузки: поток недоступен",
        extensionVerificationTitle = "Подтверждение расширения",
        extensionOpenBrowser = "Браузер",
        extensionUseInApp = "Продолжить в приложении",
        extensionVerificationDescription = "Пройдите проверку для воспроизведения и загрузок",
        extensionGrantPlaceholder = "Вставьте grant или URL обратного вызова",
        extensionApplyGrant = "Применить",
        extensionSessionVerified = "Сессия расширения подтверждена",
        extensionVerificationFailed = "Проверка расширения не удалась. Попробуйте снова.",
        extensionVerifyAction = "Подтвердить",
        extensionVerifyBannerSubtitle = "Нажмите, чтобы обновить сессию FLAC",
        downloadFailedShort = "Ошибка загрузки",
        downloadFailedNamed = { msg -> "Ошибка загрузки: $msg" },
        downloadedNamed = { title -> "Скачано: $title" },
        allTracksAlreadyDownloaded = { count -> "Все $count треков уже скачаны" },
        allTracksAlreadyDownloadedShort = "Все треки уже скачаны",
        downloadingTracksCount = { count -> "Загрузка $count треков..." },
        downloadsClearedStatus = "Загрузки очищены",
        removedFromCacheStatus = "Удалено из кэша",
        signingInYtmStatus = "Вход в YouTube Music...",
        signedInAsStatus = { name -> "Вход выполнен: $name" },
        signedInYtmStatus = "Выполнен вход в YouTube Music",
        ytmSessionMissing = "Завершите вход в YouTube Music и повторите попытку.",
        ytmConfirmLogin = "Нажмите «Войти», чтобы использовать этот аккаунт в Sonata.",
        ytmSaveFailed = "Не удалось сохранить сеанс. Повторите попытку.",
        ytmSignOutFailed = "Не удалось удалить сеанс. Повторите попытку.",
        signedOutStatus = "Выход выполнен",
        engineInitErrorStatus = { msg -> "Ошибка запуска движка: $msg" },
        recoveringStreamStatus = "Восстановление потока...",
        playbackStoppedStatus = { msg -> "Воспроизведение остановлено: $msg" },
        playbackErrorStatus = { msg -> "Ошибка воспроизведения: $msg" },
        playFailedStatus = { msg -> "Не удалось воспроизвести: $msg" },
        streamBadgeError = "Ошибка",
        updateOpeningInstaller = "Открытие установщика...",
        updatePermissionRequired = "Разрешите установку из неизвестных источников для Sonata и нажмите «Установить».",
        updateNoApkAsset = "В этом релизе не найден APK-файл.",
        updateStartingDownload = "Начало загрузки...",
        updateInstallingVersion = { ver -> "Установка Sonata v$ver..." },
        updateApkMissingRetry = "Скачанный APK не найден; попробуйте снова.",
        musicMode = "Музыка",
        videoMode = "Видео",
        videoQualityWarningTitle = "Качество звука в режиме видео",
        videoQualityWarningBody = "В режиме видео воспроизводится аудиодорожка клипа, поэтому качество звука может быть ниже, чем в режиме музыки.",
        doNotShowAgain = "Больше не показывать",
        switchToVideo = "Перейти к видео",
        videoQuality = "Качество видео",
        videoQualityAuto = "Авто",
        fullscreen = "На весь экран",
        exitFullscreen = "Выйти из полноэкранного режима",
        loadingVideo = "Загрузка видео...",
        videoUnavailableStatus = "Видео недоступно",
        upgradingQuality = "Улучшение качества",
        losslessLabel = "Lossless",
        cachedLabel = "Кэш",
        pipelineSourceOfflineDownload = "Офлайн-загрузка",
        pipelineSourceLocalMusic = "Локальная музыка",
        pipelineSourceAudioStream = "Аудиопоток",
        pipelineSourceIdle = "Ожидание",
        pipelineDspActive = "DSP активен",
        pipelineEqualizer = "Эквалайзер",
        pipelineLoudnessNorm = "Нормализация",
        pipelineNormOff = "Выкл.",
        pipelineNormReplayGainTrack = "ReplayGain (Трек)",
        pipelineNormReplayGainAlbum = "ReplayGain (Альбом)",
        pipelineNormDynamic = "Динамическая (-14 LUFS)",
        jioSaavnStreamUnavailable = "Поток JioSaavn недоступен",
        downloadStageStarting = "Запуск",
        downloadStageDownloading = "Загрузка",
        downloadStageDownloadingVideo = "Загрузка видео",
        downloadStageSaving = "Сохранение",
        mixingLabel = "Сведение",
        mixingLoopBars = { bars -> "Петля $bars такт." },
        mixingBpmGlide = { outBpm, inBpm -> "$outBpm → $inBpm BPM" },
        mixingBeatSync = "Синхронизация битов",
    ),
    settings = SettingsStrings(
        settingsTitle = "Настройки",
        settingsSubtitle = "Звук, тема, кэш",
        searchSettingsPlaceholder = "Поиск настроек...",
        searchNoMatch = { q -> "Нет настроек по запросу «$q»" },
        sectionAudioQuality = "КАЧЕСТВО ЗВУКА",
        sectionTheme = "ТЕМА",
        sectionLanguage = "ЯЗЫК",
        sectionGlassMotion = "СТЕКЛО И ДВИЖЕНИЕ",
        sectionPlayerCovers = "ПЛЕЕР И ОБЛОЖКИ",
        catPlayback = "Воспроизведение",
        streamingQuality = "Качество потока",
        downloadQuality = "Качество загрузки",
        designTheme = "Тема оформления",
        colorAppearance = "Цветовой режим",
        appLanguage = "Язык",
        appLanguageDesc = "Системный язык Android или English / Türkçe / Русский",
        langSystem = "Системный",
        langEnglish = "English",
        langTurkish = "Türkçe",
        langRussian = "Русский",
        langSystemDesc = "Автоматически повторяет язык устройства Android",
        langEnglishDesc = "Использовать английский язык",
        langTurkishDesc = "Использовать турецкий язык",
        langRussianDesc = "Использовать русский язык",
        themeModeSystem = "Система",
        themeModeLight = "Светлая",
        themeModeDark = "Тёмная",
        liquidGlass = "Liquid Glass",
        liquidGlassDesc = "Кристально прозрачная стеклянная навигация и панели",
        liquidGlassApiHint = "Требуется Android 13+ (API 33)",
        glassPerformanceMode = "Режим производительности стекла",
        glassPerformanceDesc = "Облегчённый рендеринг стекла для плавной прокрутки",
        reduceDynamicBlur = "Уменьшить динамическое размытие",
        reduceDynamicBlurDesc = "Использовать чёткое статичное стекло вместо живого",
        reduceAnimation = "Уменьшить анимацию",
        reduceAnimationDesc = "Свести к минимуму пружинные переходы и волны",
        fullScreenCoverArt = "Полноэкранная обложка",
        fullScreenCoverArtDesc = "Обложка от края до края в портретном плеере",
        animatedArtwork = "Анимированные обложки",
        animatedArtworkDesc = "Воспроизводить живые обложки, если они доступны",
        animatedArtworkCellular = "Анимация по мобильной сети",
        animatedArtworkCellularDesc = "Разрешить загрузку живых обложек без Wi-Fi",
        artworkTintedPages = "Оттенок обложки на страницах",
        fullScreenDetailCover = "Полноширинная обложка деталей",
        fullScreenDetailCoverDesc = "Растягивать обложку альбома и плейлиста за верхнюю панель",
        showTotalDuration = "Общая длительность",
        showTotalDurationDesc = "Показывать полную длительность трека вместо остатка",
        playerBackdrop = "Фон плеера",
        hdrQualitySources = "Качество и источники",
        footerQualitySources = "Средний размер рассчитан для ~3,5 мин трека. Активные потоковые расширения и JioSaavn автоматически участвуют в загрузках.",
        includeJioSaavnDownloads = "Включить JioSaavn",
        includeJioSaavnDownloadsDesc = "Искать 320 kbps AAC в JioSaavn для наивысшего качества",
        includeExtensionsDownloads = "Включить расширения в загрузки",
        includeExtensionsDownloadsDesc = "Использовать активные потоковые расширения (Lossless FLAC) при загрузке",
        autoDownloadPlayedFlac = "Автозагрузка проигрываемых FLAC",
        autoDownloadPlayedFlacDesc = "Автоматически сохранять каждый Lossless/FLAC трек офлайн (кешируется даже при выкл.)",
        autoUpgradeDownloadsToFlac = "Автообновление загрузок до FLAC",
        autoUpgradeDownloadsToFlacDesc = "Периодически проверять скачанные Opus/AAC треки и обновлять до FLAC при наличии",
        hdrStreamingAccounts = "Стриминговые аккаунты",
        providerActiveTag = "Активен",
        providerUseAction = "Выбрать",
        hdrAnonymousUsageStats = "Сообщество и статистика",
        anonymousUsageStatsTitle = "Анонимный счётчик пользователей",
        anonymousUsageStatsDesc = "Отправляет анонимный ежедневный сигнал для счётчика на сайте (без аккаунта, истории и личных данных).",
        anonymousUsageStatsFooter = "Работает одинаково в сборках GMS и FOSS. Односторонний SHA-256 хэш гарантирует учёт каждого устройства только один раз.",
        wifiOnlyDownloads = "Загрузка только по Wi-Fi",
        wifiOnlyDownloadsDesc = "Не расходовать мобильный трафик при скачивании",
        autoDownloadLiked = "Автозагрузка лайков",
        autoDownloadLikedDesc = "Автоматически скачивать понравившиеся треки",
        updateDownloadsFlac = "Обновить загрузки",
        updateDownloadsFlacDesc = "Проверить скачанные Opus-треки сейчас и обновить до FLAC при наличии",
        updateDownloadsScanning = { count -> "Проверка FLAC для $count треков…" },
        updateDownloadsProgress = { checked, total, upgraded -> "Проверено $checked / $total · обновлено до FLAC: $upgraded" },
        updateDownloadsUpgraded = { count -> "Обновлено до FLAC: $count" },
        updateDownloadsNoFlacFound = { count -> "Проверено $count треков — новых версий FLAC не найдено" },
        updateDownloadsAlreadyFlac = "Все загруженные треки уже в FLAC",
        hdrVideoDownloads = "Загрузка видеоклипов",
        footerVideoDownloads = "Если включено, для треков с клипом на YouTube Music также сохраняется видео для офлайн-режима.",
        downloadVideosIfAvailable = "Скачивать видео, если доступно",
        downloadVideosIfAvailableDesc = "Сохранять клип вместе с аудио для офлайн-просмотра",
        videoDownloadQuality = "Качество загрузки видео",
        videoDl1080Title = "Full HD (1080p)",
        videoDl1080Desc = "Максимальная чёткость для больших экранов",
        videoDl1080Size = "~45 МБ / видео",
        videoDl720Title = "HD (720p)",
        videoDl720Desc = "Отличное качество при умеренном объёме",
        videoDl720Size = "~22 МБ / видео",
        videoDl480Title = "Стандарт (480p)",
        videoDl480Desc = "Лёгкий размер для мобильных экранов",
        videoDl480Size = "~12 МБ / видео",
        videoDl360Title = "Экономия (360p)",
        videoDl360Desc = "Минимальный размер файла для офлайн-видео",
        videoDl360Size = "~7 МБ / видео",
        downloadingVideoStatus = "Загрузка видеоклипа…",
        hdrStorageLocation = "Папка и место на диске",
        footerStorageLocation = "Уже скачанные треки останутся доступными. Новые загрузки сохраняются в выбранную папку.",
        downloadLocation = "Папка загрузок",
        storageLocationInternal = "Внутренняя",
        storageLocationExternal = "Внешняя",
        storageInternalDesc = "Личная папка приложения; удаляется вместе с приложением",
        storageExternalDesc = "Общая папка Music/Sonata; видна другим плеерам",
        storageInternalLabel = "Внутренняя · Хранилище приложения",
        storageExternalLabel = "Внешняя · Music/Sonata",
        downloadedStorage = "Занято загрузками",
        removeAllDownloadsConfirmTitle = "Удалить все загрузки?",
        removeAllDownloadsConfirmBody = { count, bytes -> "Будет удалено $count загруженных треков ($bytes) из офлайн-памяти." },
        deleteAllOfflineSongs = { count -> "Удалить все $count офлайн-треков" },
        hdrQueueTransitions = "Очередь и воспроизведение",
        autoplayDesc = "Продолжать поток похожими треками после завершения очереди",
        crossfade = "Кроссфейд",
        automixTitle = "Автомикс",
        automixDesc = "Переходы по битам и вокалу на базе Beat This! small0 и Silero VAD",
        aiModels = AiModelsStrings(
            aiModelsHeader = "Локальные ИИ-модели (Hugging Face)",
            aiModelsFooter = "Загружаются напрямую с Hugging Face, проверяются SHA-256 и работают полностью локально.",
            aiModelsStatusVerified = "Проверено",
            aiModelsStatusInstalled = "Установлено",
            aiModelsStatusNotInstalled = "Не загружено",
            aiModelsRevisionPrefix = "rev",
            aiModelsDownload = "Скачать",
            aiModelsCheckUpdates = "Проверить обновления",
            aiModelsChecking = "Проверка Hugging Face…",
            aiModelsAutoUpdateTitle = "Автообновление с Hugging Face",
            aiModelsAutoUpdateDesc = "Проверять обновления ONNX-моделей по Wi-Fi (интервал 24 ч)",
            aiModelsAnalyzedCount = { n -> "Проанализировано: $n" },
            aiModelsDiscoveryCount = { n -> "Открытий: $n" },
            aiModelsClapTitle = "CLAP Audio",
            aiModelsClapDesc = "512-мерные аудио-эмбеддинги и семантические якоря для миксов открытий",
            aiModelsClapBadge = "Apache-2.0 · ~34 МБ",
            aiModelsBeatThisTitle = "Beat This! small0",
            aiModelsBeatThisDesc = "Локальное определение битов и сильных долей для плавного автомикса",
            aiModelsBeatThisBadge = "MIT · ~10 МБ",
            aiModelsSileroTitle = "Silero VAD",
            aiModelsSileroDesc = "Детекция речи/вокала для избежания наложений при кроссфейде",
            aiModelsSileroBadge = "MIT · ~0,6 МБ",
            mixingBeatThisBadge = "Beat This!",
        ),
        skipSilenceDesc = "Сокращать тихие паузы во время воспроизведения",
        sleepTimerFadeOut = "Затухание таймера сна",
        sleepTimerFadeOutDesc = "Плавно снижать громкость перед остановкой по таймеру",
        hdrSpeedAndTiming = "Скорость воспроизведения",
        hdrHomeFeed = "Лента Главной",
        footerHomeFeed = "Настройте отображение полок и обрезку видеокарточек на Главной.",
        hideRecents = "Скрыть недавние",
        hideRecentsDesc = "Скрыть полки недавних треков с Главной",
        hideTopPicks = "Скрыть рекомендации",
        hideTopPicksDesc = "Скрыть полку «Рекомендации для вас» на Главной",
        hideHomeMoods = "Скрыть «Настроение»",
        hideHomeMoodsDesc = "Скрыть карусель настроений с Главной",
        hideHomeVideos = "Скрыть видео на Главной",
        hideHomeVideosDesc = "Исключить полки с видеоклипами с Главной",
        squareVideoThumbnails = "Квадратные обложки видео",
        squareVideoThumbnailsDesc = "Обрезать видео 16:9 до квадрата 1:1",
        hideLyricsPreview = "Скрыть превью текста",
        hideLyricsPreviewDesc = "Убрать строку текста над полосой перемотки",
        blurUnfocusedLyrics = "Размытие неактивных строк",
        blurUnfocusedLyricsDesc = "Мягко размывать прошлые и следующие строки текста",
        wordByWordSync = "Синхронизация по словам",
        wordByWordSyncDesc = "Предпочитать караоке с пословной синхронизацией",
        translateLyricsDesc = "Показывать перевод под оригинальной строкой",
        translationLanguage = "Язык перевода",
        romanizeLyricsDesc = "Транслитерировать японский, корейский и кириллицу",
        globalLyricOffset = "Общий сдвиг текста",
        footerAppearanceTheme = "Каждая тема оформления меняет структуру интерфейса и поддерживает светлый, тёмный и системный режимы.",
        hdrDisplayRendering = "Экран и рендеринг",
        footerDisplayRendering = "Снижение частоты кадров или облегчённый режим стекла уменьшают нагрузку на GPU и экономят заряд.",
        refreshRateHigh = "Повышенная частота 120 Гц",
        refreshRateDesc = "Плавная прокрутка и анимация с высокой частотой",
        hdrStorageCache = "Хранилище и кэш",
        downloadedSongs = "Скачанные треки",
        clearAudioCache = "Очистить кэш аудио и текстов",
        clearAudioCacheDesc = "Удалить кэшированные аудиосегменты и тексты песен",
        pageCacheLabel = "Кэш страниц",
        cacheLimitLabel = "Лимит кэша",
        cacheBreakdownAudio = "Аудиопотоки",
        cacheBreakdownArtwork = "Обложки",
        cacheBreakdownCanvas = "Анимация обложек",
        cacheBreakdownTotal = "Всего кэша",
        editLocalMetadata = "Изменить теги",
        metadataTitle = "Название",
        metadataArtist = "Исполнитель",
        metadataAlbum = "Альбом",
        metadataAlbumArtist = "Исполнитель альбома",
        metadataYear = "Год",
        metadataGenre = "Жанр",
        metadataTrackNumber = "№ трека",
        metadataComment = "Комментарий",
        metadataChooseCover = "Выбрать обложку",
        metadataRemoveCover = "Удалить обложку",
        metadataSaveSuccess = "Теги сохранены",
        metadataSaveFailed = "Не удалось сохранить теги",
        metadataReadFailed = "Не удалось прочитать теги",
        clearImageCache = "Очистить кэш обложек",
        clearImageCacheDesc = "Удалить кэшированные обложки из памяти и с диска",
        hdrPlayerSystem = "Плеер и система",
        hideStatusBarPlayer = "Скрывать строку состояния",
        hideStatusBarPlayerDesc = "Полноэкранный режим в окне «Сейчас играет»",
        hideQualityBadge = "Скрыть значок качества",
        hideQualityBadgeDesc = "Убрать плашку формата звука под полосой прогресса",
        stopMusicOnClose = "Останавливать при закрытии",
        stopMusicOnCloseDesc = "Останавливать воспроизведение при смахивании приложения",
        showNerdStats = "Техническая статистика",
        showNerdStatsDesc = "Показывать кодек, битрейт, частоту и источник кэша в плеере",
        hdrYtmAccount = "Аккаунт YouTube Music",
        connectedStatus = "Подключено",
        ytmSessionActive = "Сессия YouTube Music активна",
        signInYtmSettingsSubtitle = "Войдите для персональных подборок, плейлистов и лайков",
        signOutDesc = "Очистить локальные cookie сессии YouTube Music",
        signInYtmTitle = "Войти в YouTube Music",
        signInYtmDesc = "Открыть встроенный браузер для входа",
        hdrAboutUpdates = "О приложении и обновления",
        sonataVersion = "Версия Sonata",
        downloadUpdateVersion = { ver -> "Скачать обновление ($ver)" },
        openReleaseApk = "Открыть загрузку APK",
        checkForUpdates = "Проверить обновления",
        checkingForUpdates = "Проверка обновлений...",
        compareGithubReleases = "Сравнить текущую сборку с GitHub Releases",
        footerStreamingQuality = "Более высокие уровни выбирают Opus 251 / AAC 320 kbps при наличии.",
        hdrOrderedHighestToSmallest = "От максимального к экономичному",
        footerDownloadQuality = "Средний размер рассчитан для ~3,5 мин трека. Реальный размер зависит от длины и кодека.",
        qualityLossless = "Максимальное",
        qualityHigh = "Высокое",
        qualityMedium = "Среднее",
        qualityLow = "Экономия трафика",
        qualityLosslessDetail = "Максимальное / Lossless",
        qualityHighDetail = "Высокое (256–320 kbps)",
        qualityMediumDetail = "Среднее (128 kbps)",
        qualityLowDetail = "Экономия данных (64 kbps)",
        qualityLosslessDesc = "Поток с наивысшим доступным битрейтом (с поддержкой расширений)",
        qualityHighDesc = "Лучший баланс качества и скорости запуска",
        qualityMediumDesc = "Стандартный битрейт потока",
        qualityLowDesc = "Минимальный расход мобильного трафика",
        dlHighest = "Наивысшее",
        dlHigh = "Высокое",
        dlStandard = "Стандартное",
        dlLow = "Экономия",
        themeBasicDesc = "Монохромный редакционный дизайн",
        backdropMesh = "Сетка обложки",
        backdropWaves = "Волны палитры",
        backdropBlurred = "Размытая обложка",
        backdropMeshDesc = "Цветовая сетка, построенная из обложки альбома",
        backdropWavesDesc = "Плавный анимированный градиент палитры",
        backdropBlurredDesc = "Мягко размытая обложка во весь экран",
        loudnessNormalization = "Выравнивание громкости",
        loudnessNormalizationDesc = "Поддерживать ровную воспринимаемую громкость между треками",
        normModeOff = "Выкл.",
        normModeOffDesc = "Побитово-точное воспроизведение без изменения громкости",
        normModeReplayGainTrack = "ReplayGain (Трек)",
        normModeReplayGainTrackDesc = "Использовать теги ReplayGain трека для выравнивания громкости",
        normModeReplayGainAlbum = "ReplayGain (Альбом)",
        normModeReplayGainAlbumDesc = "Сохранять относительную громкость между треками в альбоме",
        normModeDynamic = "Динамическая (-14 LUFS)",
        normModeDynamicDesc = "Адаптивная RMS-нормализация в реальном времени (цель -14 LUFS)",
        equalizerTitle = "10-полосный эквалайзер",
        eqPresetFlat = "Ровный",
        eqPresetHarman = "Harman",
        eqPresetBassBoost = "Усиление баса",
        eqPresetDeepSub = "Глубокий бас",
        eqPresetVocal = "Вокал",
        eqPresetAcoustic = "Акустика",
        eqPresetElectronic = "Электроника",
        eqPresetRock = "Рок",
        eqPresetClassical = "Классика",
        eqPresetLateNight = "Ночной режим",
        eqPresetTrebleSparkle = "Чёткие верха",
        eqPresetPodcast = "Подкаст",
        eqPresetCustom = "Свой",
        storageFreeOf = { free, total -> "Свободно $free из $total" },
    ),
    discord = DiscordStrings(
        catDiscord = "Discord Rich Presence",
        discordSummary = "Мобильный Discord RPC и статус прослушивания",
        hdrDiscordAccount = "Аккаунт Discord",
        hdrDiscordPresence = "Отображение статуса",
        discordSignInTitle = "Войти в Discord",
        discordSignInSubtitle = "Авторизуйтесь в Discord для показа статуса прослушивания",
        discordSignInCompleting = "Завершение входа...",
        discordSignInVerifying = "Проверка сессии Discord...",
        discordSignInVerifyFailed = "Не удалось проверить сессию Discord. Нажмите «Повторить».",
        discordTokenTab = "Токен",
        discordWebTab = "Веб",
        discordManualTokenTitle = "Вход по токену Discord",
        discordManualTokenHint = "Вставьте токен аккаунта Discord, чтобы подключить Rich Presence напрямую без WebView.",
        discordManualTokenLabel = "Токен Discord",
        discordManualTokenInvalid = "Недействительный или истекший токен Discord.",
        discordSignInAction = "Войти в Discord",
        discordSignInActionDesc = "Подключите аккаунт Discord для мобильного Rich Presence",
        discordSignOutAction = "Выйти из Discord",
        discordSignOutDesc = "Очистить локальную сессию Discord и остановить RPC",
        discordConsentTitle = "Уведомление о Discord Rich Presence",
        discordConsentBody = "Sonata подключается напрямую к Discord Gateway с использованием вашей сессии Discord, чтобы статус прослушивания отображался с телефона без ПК.\n\nУчётные данные сессии хранятся только локально на устройстве, исключены из резервных копий настроек и не логируются.",
        discordConsentContinue = "Понятно, продолжить",
        discordEnableRpc = "Включить Discord Rich Presence",
        discordEnableRpcDesc = "Показывать текущий трек в вашем профиле Discord",
        discordActivityType = "Тип активности",
        discordActivityListening = "Слушает",
        discordActivityPlaying = "Играет",
        discordActivityWatching = "Смотрит",
        discordActivityCompeting = "Соревнуется",
        discordShowTimestamps = "Показывать таймер трека",
        discordShowTimestampsDesc = "Отображать прогресс с учётом скорости воспроизведения",
        discordShowArtwork = "Показывать обложку трека",
        discordShowArtworkDesc = "Проксировать обложки через внешние ресурсы Discord",
        discordShowButtons = "Показывать кнопку «Слушать»",
        discordShowButtonsDesc = "Добавить кнопку «Слушать в Sonata» в карточку активности",
        discordSimpleSummaryTitle = "Обложка, название и исполнитель",
        discordSimpleSummaryDesc = "Всегда показываются статус прослушивания, обложка, название, исполнитель и постоянные кнопки «Listen on <Platform>» и «Get Sonata».",
        discordStatusLabel = "Статус подключения",
        discordStatusConnected = "Подключено",
        discordStatusConnectedAs = { user -> "Подключено: $user" },
        discordStatusConnecting = "Подключение к Discord Gateway...",
        discordStatusReconnecting = "Переподключение к Discord...",
        discordStatusDisconnected = "Отключено",
        discordStatusAuthFailed = "Сессия истекла или отклонена — войдите снова",
        discordStatusConnectionFailed = "Ошибка подключения",
        discordStatusError = { err -> "Ошибка подключения: $err" },
        discordReconnect = "Переподключить Gateway",
        discordWebViewRendererGoneTitle = "Страница входа Discord была остановлена системой",
        discordWebViewRendererGoneBody = "Нажмите «Повторить», чтобы перезагрузить страницу входа Discord.",
        discordWebViewUnavailableTitle = "WebView недоступен на этом устройстве",
        discordWebViewUnavailableBody = "Не удалось загрузить системный WebView. Повторите попытку или обновите Android System WebView.",
        discordWebViewLoadErrorTitle = "Не удалось загрузить Discord",
        discordWebViewLoadErrorBody = "Проверьте подключение к интернету, VPN или персональный DNS и попробуйте снова.",
    ),
    eq = EqStrings(
        eqCustomPresets = "Пользовательские пресеты",
        eqSavePreset = "Сохранить пресет",
        eqSavePresetTitle = "Сохранить пресет эквалайзера",
        eqPresetNamePlaceholder = "Название пресета",
        eqPresetNameHint = "До 48 символов; имена встроенных пресетов зарезервированы.",
        eqPresetNameReservedError = "Это имя зарезервировано для встроенного пресета.",
        eqPresetNameTooLongError = "Название пресета не должно превышать 48 символов.",
        eqDeletePreset = "Удалить пресет",
        eqAutoPerDevice = "Авто-EQ по устройству",
        eqAutoPerDeviceDesc = "Автоматически переключать пресет эквалайзера при смене устройства вывода",
        eqActiveOutputDevice = "Активное устройство вывода",
        eqDeviceBindingAction = "Пресет устройства",
        eqDeviceNoPreset = "Без пресета (оставить текущий)",
        eqSavedDeviceBindings = "Сохранённые привязки устройств",
        eqUnbindDevice = "Удалить привязку устройства",
        eqDeviceKindBluetooth = "Bluetooth",
        eqDeviceKindUsb = "USB",
        eqDeviceKindWired = "Проводное",
        eqDeviceKindSpeaker = "Динамик",
        eqDeviceKindOther = "Аудиовыход",
        eqDeviceLabelBluetoothAudio = "Bluetooth-аудио",
        eqDeviceLabelUsbAudio = "USB-аудио",
        eqDeviceLabelWiredHeadphones = "Проводные наушники",
        eqStudioTitle = "Студийный эквалайзер",
        eqOpenStudio = "Открыть студию EQ",
        eqTabGraphic = "Графический",
        eqTabParametric = "Параметрический",
        eqTabToneStage = "Тон и сцена",
        eqBypassAb = "A/B",
        eqBypassed = "Обход",
        eqActive = "Активен",
        eqPreamp = "Предусиление",
        eqAutoHeadroom = "Авто-запас",
        eqSoftLimiter = "Мягкий лимитер",
        eqReset = "Сброс",
        eqImportAutoEq = "Импорт AutoEQ (.txt)",
        eqImportAutoEqSuccess = "Профиль AutoEQ применён",
        eqImportAutoEqError = "Не найдены корректные фильтры EqualizerAPO",
        eqFilterType = "Фильтр",
        eqFilterPeaking = "Пиковый (PK)",
        eqFilterLowShelf = "Низкий шельф (LS)",
        eqFilterHighShelf = "Высокий шельф (HS)",
        eqFilterLowPass = "ФНЧ (LP)",
        eqFilterHighPass = "ФВЧ (HP)",
        eqFrequency = "Частота",
        eqGain = "Усиление",
        eqQualityQ = "Добротность Q",
        eqBandEnabled = "Полоса включена",
        eqBassTone = "Бас-шельф",
        eqTrebleTone = "ВЧ-шельф",
        eqStereoBalance = "Баланс Л / П",
        eqStereoWidth = "Стереоширина",
        eqHeadphoneCrossfeed = "Кроссфид для наушников",
        eqBalanceLeft = "Левый",
        eqBalanceCenter = "Центр",
        eqBalanceRight = "Правый",
    ),
    smartSync = SmartSyncStrings(
        hdrSmartOfflineSync = "Умная офлайн-синхронизация",
        footerSmartOfflineSync = "Автоматически сохраняет закреплённые плейлисты и понравившиеся треки в пределах лимита памяти. Существующие загрузки не удаляются.",
        smartOfflineSync = "Умная офлайн-синхронизация",
        smartOfflineSyncDesc = "Автоматически поддерживать выбранные источники в офлайне",
        smartSyncPinnedPlaylists = "Закреплённые плейлисты",
        smartSyncPinnedPlaylistsDesc = "Скачивать треки из закреплённых плейлистов и альбомов",
        smartSyncLikedSongs = "Понравившиеся треки",
        smartSyncLikedSongsDesc = "Сохранять понравившиеся треки YouTube Music офлайн",
        smartSyncWifiOnly = "Синхронизация только по Wi-Fi",
        smartSyncWifiOnlyDesc = "Ставить на паузу в мобильных сетях",
        smartSyncPersonalMixes = "Персональные миксы",
        smartSyncPersonalMixesDesc = "Кэшировать миксы и очищать устаревшие ротированные треки",
        smartSyncRequireCharging = "Только на зарядке",
        smartSyncRequireChargingDesc = "Синхронизировать только при подключённом питании",
        backgroundChargingAnalysis = "Анализ на зарядке",
        backgroundChargingAnalysisDesc = "Тихий офлайн-анализ локальных треков во время простоя и зарядки",
        smartSyncStorageLimit = "Лимит памяти",
        smartSyncIntervalLabel = "Интервал синхронизации",
        smartSyncIntervalHoursChip = { h -> "${h} ч" },
        smartSyncStorageUsage = { used, limitGb -> "$used / $limitGb ГБ" },
        smartSyncNow = "Синхронизировать",
        smartSyncCancel = "Отменить",
        smartSyncRunning = { done, total -> if (total > 0) "Синхронизация $done / $total…" else "Подготовка…" },
        smartSyncUpToDate = "Актуально",
        smartSyncPausedWifi = "Пауза: мобильная сеть",
        smartSyncLimitReached = { limitGb -> "Достигнут лимит $limitGb ГБ" },
        smartSyncNoSources = "Выберите хотя бы один источник",
        smartSyncFailed = "Ошибка синхронизации",
        smartSyncCompleted = { count -> "Синхронизировано: $count" },
    ),
    servers = RussianServerStrings,
    themes = RussianThemeOverhaulStrings,
    lyricShare = RussianLyricShareStrings,
    audioOutput = RussianAudioOutputStrings,
    onboarding = RussianOnboardingStrings,
    fontPicker = RussianFontPickerStrings,
    overhaulExtra = RussianOverhaulExtraStrings,
    settingsV2 = RussianSettingsV2Strings,
    widget = RussianWidgetStrings,
    accountArtists = RussianAccountArtistsStrings,
    lyricsProvider = RussianLyricsProviderStrings,
    providerAuth = RussianProviderAuthAndDownloadStrings,
)

private val fanSubtitle = Regex("""([\d\s,.]+(?:\.\d+)?[KM]?)\s+(?:fans|hayran|поклонников?)""", RegexOption.IGNORE_CASE)
private val tracksCountSubtitle = Regex("""(\d+)\s+(?:tracks?|songs?|parça|şarkı|трек(?:ов|а)?)""", RegexOption.IGNORE_CASE)
private val tracksAndFansSubtitle = Regex("""(\d+)\s+(?:tracks?|songs?|parça|şarkı|трек(?:ов|а)?)\s*[-·•]\s*([\d\s,.]+(?:\.\d+)?[KM]?)\s+(?:fans|hayran|поклонников?)""", RegexOption.IGNORE_CASE)

internal fun localizeHomeSubtitle(raw: String, kind: AndroidHomeCardKind, strings: SonataStrings): String {
    val trimmed = raw.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    when (lower) {
        "artist", "deezer artist", "qobuz artist", "tidal artist", "sanatçı", "исполнитель" -> return strings.artistDefault
        "mood", "ruh hali", "настроение" -> return when (strings) {
            TurkishSonataStrings -> "Ruh Hali"
            RussianSonataStrings -> "Настроение"
            else -> "Mood"
        }
        "mood & genre", "moods & genres", "ruh halleri ve türler", "настроения и жанры" -> return strings.allMoodsAndGenres
        "infinite personalized mix", "sınırsız kişisel miks", "бесконечный персональный микс" -> return strings.feed.infinitePersonalizedMix
        "deezer mix", "deezer miksi", "микс deezer" -> return strings.feed.deezerMix
        "album", "albüm", "альбом" -> return strings.albumLabel
        "single", "tekli", "сингл" -> return strings.singleLabel
        "playlist", "çalma listesi", "oynatma listesi", "плейлист" -> return strings.playlistLabel
        "song", "track", "şarkı", "parça", "трек" -> return strings.trackLabel
        "video", "music video", "müzik videosu", "видео" -> return strings.videos
        "offline playlist", "çevrimdışı çalma listesi", "çevrimdışı liste", "офлайн-плейлист" -> return strings.offlinePlaylist
        "offline library", "çevrimdışı kitaplık", "офлайн-медиатека" -> return strings.offlineLibrary
    }
    if (lower.startsWith("by ") && trimmed.length > 3) {
        return trimmed.substring(3).trim()
    }
    tracksAndFansSubtitle.matchEntire(trimmed)?.let { m ->
        val count = m.groupValues[1].toIntOrNull()
        val fans = m.groupValues[2].trim()
        if (count != null && fans.isNotEmpty()) {
            return "${strings.tracksCount(count)} · ${strings.feed.fanCount(fans)}"
        }
    }
    if (kind == AndroidHomeCardKind.PLAYLIST || tracksCountSubtitle.matches(trimmed)) {
        tracksCountSubtitle.matchEntire(trimmed)?.let { m ->
            m.groupValues[1].toIntOrNull()?.let { return strings.tracksCount(it) }
        }
    }
    if (fanSubtitle.matches(trimmed)) {
        fanSubtitle.matchEntire(trimmed)?.let { return strings.feed.fanCount(it.groupValues[1].trim()) }
    }
    return raw
}

internal fun localizeKindLabel(raw: String?, strings: SonataStrings): String {
    val trimmed = raw.orEmpty().trim()
    if (trimmed.isEmpty()) return ""
    return when (trimmed.lowercase(Locale.ROOT)) {
        "album", "albüm", "альбом" -> strings.albumLabel
        "single", "tekli", "сингл" -> strings.singleLabel
        "ep" -> "EP"
        "playlist", "çalma listesi", "oynatma listesi", "liste", "плейлист" -> strings.playlistLabel
        "offline library", "çevrimdışı kitaplık", "офлайн-медиатека" -> strings.offlineLibrary
        "offline playlist", "çevrimdışı çalma listesi", "çevrimdışı liste", "офлайн-плейлист" -> strings.offlinePlaylist
        "artist", "deezer artist", "qobuz artist", "tidal artist", "sanatçı", "исполнитель" -> strings.artistDefault
        "song", "track", "parça", "şarkı", "трек" -> strings.trackLabel
        "radio", "radio mix", "radyo", "radyo miksi", "радио", "радио-микс" -> strings.radioMixEyebrow
        "podcast", "podcasts", "podcastler", "подкасты" -> strings.moodPodcasts
        else -> trimmed
    }
}

internal fun localizePlaylistName(
    id: String,
    rawName: String,
    strings: SonataStrings,
): String {
    val normId = id.trim().lowercase(Locale.ROOT)
    if (normId == "vllm" || normId == "lm" ||
        normId == "deezer:liked" || normId == "tidal:liked" || normId == "qobuz:liked"
    ) {
        return strings.likedSongs
    }
    val lower = rawName.trim().lowercase(Locale.ROOT)
    if (lower == "liked songs" || lower == "liked music" || lower == "liked tracks") {
        return strings.likedSongs
    }
    return rawName
}

internal enum class HomeChart { SONGS, ARTISTS, MOST_PLAYED_ARTISTS, POPULAR, MOST_STREAMED, PLAYLISTS, ALBUMS }

internal fun homeChart(title: String): HomeChart? = when (title.trim().lowercase(Locale.ROOT)) {
    "top songs", "top tracks", "popular songs", "popular tracks", "top worldwide", "top global",
    "popüler şarkılar", "en popüler şarkılar", "dünya çapında popüler",
    "популярные треки", "популярные песни", "топ треков", "топ песен", "мировой топ" -> HomeChart.SONGS
    "top artists", "popular artists", "popüler sanatçılar", "популярные исполнители" -> HomeChart.ARTISTS
    "most played artists", "most listened artists", "most listened to artists", "your top artists",
    "en çok dinlenen sanatçılar", "самые прослушиваемые исполнители" -> HomeChart.MOST_PLAYED_ARTISTS
    "popular", "popular now", "popülerler", "популярное" -> HomeChart.POPULAR
    "most streamed", "most played", "en çok dinlenenler", "en çok çalınanlar", "самые прослушиваемые" -> HomeChart.MOST_STREAMED
    "top playlist", "top playlists", "popular playlists", "popüler çalma listeleri", "популярные плейлисты" -> HomeChart.PLAYLISTS
    "top albums", "popular albums", "popüler albümler", "популярные альбомы" -> HomeChart.ALBUMS
    else -> null
}

/**
 * Localizes well-known provider feed shelf titles while preserving unknown titles verbatim.
 */
fun localizeShelfTitle(raw: String, strings: SonataStrings): String {
    val trimmed = raw.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    if (lower.startsWith("similar to ") && trimmed.length > "similar to ".length) {
        return strings.similarToPrefix(trimmed.substring("similar to ".length).trim())
    }
    if (lower.startsWith("more like ") && trimmed.length > "more like ".length) {
        return strings.similarToPrefix(trimmed.substring("more like ".length).trim())
    }
    if (lower.startsWith("more from ") && trimmed.length > "more from ".length) {
        return strings.moreFromPrefix(trimmed.substring("more from ".length).trim())
    }
    if (lower.startsWith("because you listened to ") && trimmed.length > "because you listened to ".length) {
        return strings.becauseYouListenedToPrefix(trimmed.substring("because you listened to ".length).trim())
    }
    if (lower.startsWith("inspired by ") && trimmed.length > "inspired by ".length) {
        return strings.becauseYouListenedToPrefix(trimmed.substring("inspired by ".length).trim())
    }
    if (lower.startsWith("похоже на ") && trimmed.length > "похоже на ".length) {
        return strings.similarToPrefix(trimmed.substring("похоже на ".length).trim())
    }
    if (lower.startsWith("ещё от ") && trimmed.length > "ещё от ".length) {
        return strings.moreFromPrefix(trimmed.substring("ещё от ".length).trim())
    }
    return when (lower) {
        "quick picks", "hızlı seçimler", "быстрый выбор" -> strings.quickPicks
        "listen again", "back to your favorites", "jump back in", "tekrar dinle", "tekrar dinleyin", "послушать снова" -> strings.lastPlayed
        "recently played", "recents", "son çalınanlar", "son dinlenenler", "недавние треки", "недавно прослушанное", "недавние" -> strings.recentlyPlayedFallback
        "forgotten favorites", "unutulan favoriler", "забытое любимое" -> strings.forgottenFavorites
        "recommended albums", "suggested albums", "suggested albums for you", "önerilen albümler", "sana özel albümler", "рекомендуемые альбомы" -> strings.recommendedAlbums
        "new releases", "new arrivals", "suggested new albums", "popular releases", "yeni çıkanlar", "новые релизы" -> strings.newReleases
        "new releases for you", "new for you", "suggested new tracks", "suggested tracks for you", "sizin için yeni çıkanlar", "senin için yeni çıkanlar", "новинки для вас" -> strings.newReleasesForYou
        "trending", "trending songs", "rising", "trendler", "в тренде" -> strings.trending
        "charts", "top charts", "listeler", "sıralamalar", "чарты", "хит-парад" -> strings.charts
        "find your mood", "ruh halini seç", "ruh halinizi seçin", "подберите настроение", "выберите настроение" -> strings.findYourMood
        "moods & genres", "moods and genres", "mood & genre", "explore by genre", "moods", "genres", "ruh halleri ve türler", "настроения и жанры" -> strings.allMoodsAndGenres
        "similar artists", "benzer sanatçılar", "похожие исполнители" -> strings.similarArtists
        "fans might also like", "hayranlar şunları da beğenebilir", "hayranların beğenebileceği diğer sanatçılar", "может понравиться" -> strings.fansMightLike
        "from your library", "kitaplığından", "из вашей медиатеки" -> strings.fromYourLibrary
        "mixed for you", "mixes for you", "custom mixes", "senin için mikslendi", "sizin için derlenenler", "sizin için miksler", "микс для вас", "миксы для вас" -> strings.mixedForYou
        "shelf_signature_mixes", "signature mixes", "öne çıkan miksler", "фирменные миксы" -> strings.shelfSignatureMixes
        "shelf_your_mixes", "your mixes", "my mixes", "daily mixes", "mikslerin", "ваши миксы" -> strings.shelfYourMixes
        "shelf_mood_mixes", "mood mixes", "ruh hali miksleri", "миксы по настроению" -> strings.shelfMoodMixes
        "music videos", "müzik videoları", "музыкальные клипы" -> strings.musicVideos
        "featured playlists for you", "suggested playlists for you", "playlists you'll love", "playlists you’ll love",
        "sana özel öne çıkan oynatma listeleri", "senin için öne çıkan çalma listeleri", "подборки для вас" -> strings.featuredPlaylistsForYou
        "from the community", "topluluktan", "от сообщества" -> strings.fromTheCommunity
        "your mix", "miksin", "senin miksin", "ваш микс" -> strings.feed.yourMix
        "mixes & stations", "mixes and stations", "miksler ve istasyonlar", "миксы и станции" -> strings.feed.mixesAndStations
        "deezer curated playlists", "curated playlists", "deezer seçkileri", "подборки deezer" -> strings.feed.deezerCurated
        "qobuz curated playlists", "qobuz seçkileri", "подборки qobuz" -> strings.feed.qobuzCurated
        "deezer stations", "deezer istasyonları", "станции deezer" -> strings.feed.deezerStations
        "mood & theme mixes", "mood and theme mixes", "ruh hali ve tema miksleri", "миксы по настроению и темам" -> strings.feed.moodAndThemeMixes
        "qobuz editorial stations", "qobuz editör istasyonları", "редакционные станции qobuz" -> strings.feed.qobuzEditorialStations
        "curated mixes", "seçilmiş miksler", "авторские миксы" -> strings.feed.curatedMixes
        "ideal discography", "ideal diskografi", "i̇deal diskografi", "идеальная дискография" -> strings.feed.idealDiscography
        "press awards", "basın ödülleri", "награды прессы" -> strings.feed.pressAwards
        "fresh playlists", "yeni çalma listeleri", "новые плейлисты" -> strings.feed.freshPlaylists
        "editors' picks", "editor's picks", "editors’ picks", "editor's selection", "editörün seçimleri", "выбор редакции" -> strings.feed.editorsPicks
        "staff picks", "editör seçimleri" -> strings.feed.staffPicks
        "essential albums", "temel albümler", "главные альбомы" -> strings.feed.essentialAlbums
        "trending playlists", "trend çalma listeleri", "плейлисты в тренде" -> strings.feed.trendingPlaylists
        "made for you", "for you", "just for you", "senin için", "sizin için", "для вас" -> strings.feed.madeForYou
        "recommended for you", "recommended", "senin için önerilenler", "sizin için önerilenler", "рекомендации для вас" -> strings.feed.recommendedForYou
        "daily discovery", "my daily discovery", "daily", "discover", "günlük keşif", "keşfet", "ежедневные открытия" -> strings.feed.dailyDiscovery
        "radio stations", "stations", "radyo istasyonları", "радиостанции" -> strings.feed.radioStations
        "top worldwide", "top global", "worldwide", "global hits", "top universal", "dünya çapında popüler", "мировой топ" -> strings.feed.topWorldwide
        "featured albums", "öne çıkan albümler", "избранные альбомы" -> strings.feed.featuredAlbums
        "genre playlists", "türlere göre çalma listeleri", "плейлисты по жанрам" -> strings.feed.genrePlaylists
        "best of per genre" -> when (strings) {
            TurkishSonataStrings -> "Türe göre en iyiler"
            RussianSonataStrings -> "Лучшее по жанрам"
            else -> trimmed
        }
        "album obsessions this year" -> when (strings) {
            TurkishSonataStrings -> "Bu yılın en çok dinlenen albümleri"
            RussianSonataStrings -> "Главные альбомы этого года"
            else -> trimmed
        }
        "deezer team's favourites", "deezer team’s favourites", "deezer team's favorites", "deezer team’s favorites" -> when (strings) {
            TurkishSonataStrings -> "Deezer ekibinin favorileri"
            RussianSonataStrings -> "Выбор команды Deezer"
            else -> trimmed
        }
        "artists who defined the year" -> when (strings) {
            TurkishSonataStrings -> "Yıla damga vuran sanatçılar"
            RussianSonataStrings -> "Исполнители года"
            else -> trimmed
        }
        "most loved album covers" -> when (strings) {
            TurkishSonataStrings -> "Çok beğenilen albüm kapakları"
            RussianSonataStrings -> "Лучшие обложки альбомов"
            else -> trimmed
        }
        "top picks for you", "senin için seçilenler", "sizin için seçilenler", "sizin için en iyi seçimler", "лучшее для вас" -> strings.topPicksForYou
        "latest release", "en son çıkan", "последний релиз" -> strings.latestRelease
        "albums & singles", "albümler ve tekliler", "albümler ve single'lar", "альбомы и синглы" -> strings.albumsAndSingles
        "covers & remixes", "covers and remixes", "cover ve remiksler", "каверы и ремиксы" -> strings.coversAndRemixes
        "live performances", "canlı performanslar", "живые выступления" -> strings.livePerformances
        "featured on", "yer aldığı diğer albümler", "участие в релизах" -> strings.featuredOn
        "your playlists", "çalma listelerin", "senin çalma listelerin", "ваши плейлисты" -> strings.yourPlaylists
        "playlists", "çalma listeleri", "плейлисты" -> strings.playlists
        "albums", "albümler", "альбомы" -> strings.albums
        "singles", "tekliler", "синглы" -> strings.singles
        "singles & eps", "tekliler ve ep'ler", "синглы и ep" -> strings.singlesAndEps
        "artists", "sanatçılar", "исполнители" -> strings.artists
        "songs", "şarkılar", "parçalar", "треки" -> strings.songs
        "videos", "videolar", "видео" -> strings.videos
        else -> when (homeChart(lower)) {
            HomeChart.SONGS -> strings.topSongs
            HomeChart.ARTISTS -> strings.feed.topArtists
            HomeChart.MOST_PLAYED_ARTISTS -> strings.feed.mostPlayedArtists
            HomeChart.POPULAR -> strings.feed.popular
            HomeChart.MOST_STREAMED -> strings.feed.mostStreamed
            HomeChart.PLAYLISTS -> strings.feed.topPlaylists
            HomeChart.ALBUMS -> strings.feed.topAlbums
            null -> trimmed
        }
    }
}

/**
 * Localizes common mood & genre labels across supported app languages (all 4 streaming providers).
 */
fun localizeMoodTitle(raw: String, strings: SonataStrings): String {
    val trimmed = raw.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    val base = when (lower) {
        "relax", "rahatlama", "расслабление" -> strings.moodRelax
        "workout", "fitness", "antrenman", "egzersiz", "тренировка" -> strings.moodWorkout
        "energize", "energy", "enerji", "энергия" -> strings.moodEnergize
        "focus", "concentration", "odaklanma", "концентрация" -> strings.moodFocus
        "commute", "yolculuk", "в дорогу" -> strings.moodCommute
        "party", "parti", "вечеринка" -> strings.moodParty
        "sleep", "uyku", "сон" -> strings.moodSleep
        "feel good", "iyi hisset", "хорошее настроение" -> strings.moodFeelGood
        "romance", "romantizm", "романтика" -> strings.moodRomance
        "sad", "üzgün", "грусть" -> strings.moodSad
        "feeling blue", "hüzünlü", "светлая грусть" -> strings.moodFeelingBlue
        "heartbreak", "kalp kırıklığı", "разбитое сердце" -> strings.moodHeartbreak
        "chill", "dinlenme", "чилл" -> strings.moodChill
        "podcasts", "podcastler", "подкасты" -> strings.moodPodcasts
        "charts", "listeler", "чарты" -> strings.charts
        "new releases", "new", "yeni çıkanlar", "новинки" -> strings.newReleases
        "for you", "senin için", "для вас" -> strings.feed.madeForYou
        else -> null
    }
    if (base != null) return base
    if (strings == TurkishSonataStrings) {
        return when (lower) {
            "dance" -> "Dans"
            "dance & edm", "dance and edm" -> "Dans ve EDM"
            "alternative" -> "Alternatif"
            "indie & alternative", "indie and alternative" -> "Indie & Alternatif"
            "electro", "electronic" -> "Elektronik"
            "classical" -> "Klasik"
            "jazz" -> "Caz"
            "acoustic" -> "Akustik"
            "piano" -> "Piyano"
            "nature" -> "Doğa"
            "gaming" -> "Oyun dünyası"
            "anime", "animeverse", "anime universe" -> "Anime Evreni"
            "kids", "children", "family" -> "Çocuk"
            "at home", "home", "homelife" -> "Evde"
            "summer" -> "Yaz"
            "discovery", "discover" -> "Keşif"
            "essentials" -> "Eskimeyenler"
            "soul & funk", "soul and funk" -> "Soul ve Funk"
            "folk & singer-songwriter", "folk and singer-songwriter" -> "Folk ve şarkıcı-söz yazarı"
            "films/games", "film/games", "soundtracks", "movies & series", "film & tv" -> "Filmler ve Diziler"
            "animation" -> "Animasyon"
            "african music", "african" -> "Afrika müziği"
            "arabic music", "arabic" -> "Arap müziği"
            "asian music", "asian" -> "Asya müziği"
            "indian music", "indian" -> "Hint müziği"
            "latin music", "latin" -> "Latin müziği"
            "caribbean music", "caribbean" -> "Karayip müziği"
            "brazilian music", "brazilian" -> "Brezilya müziği"
            "french music", "french" -> "Fransız müziği"
            "japanese music", "japanese" -> "Japon müziği"
            "turkish music", "turkish" -> "Türkçe müzik"
            "world", "world music" -> "Dünya müziği"
            "love" -> "Aşk"
            "happy" -> "Mutlu"
            "rock", "pop", "hip-hop", "metal", "r&b", "country", "reggae", "blues", "k-pop" -> trimmed
            "lo-fi", "lofi" -> "Lo-Fi"
            else -> trimmed
        }
    }
    if (strings == RussianSonataStrings) {
        return when (lower) {
            "dance", "dans" -> "Танцевальная"
            "dance & edm", "dance and edm", "dans ve edm" -> "Танцы и EDM"
            "alternative", "alternatif" -> "Альтернатива"
            "indie & alternative", "indie and alternative" -> "Инди и альтернатива"
            "electro", "electronic", "elektronik" -> "Электроника"
            "classical", "klasik" -> "Классика"
            "jazz", "caz" -> "Джаз"
            "acoustic", "akustik" -> "Акустика"
            "piano", "piyano" -> "Фортепиано"
            "nature", "doğa" -> "Природа"
            "gaming", "oyun dünyası" -> "Игры"
            "anime", "animeverse", "anime universe", "anime evreni" -> "Аниме"
            "kids", "children", "family", "çocuk" -> "Детям"
            "at home", "home", "homelife", "evde" -> "Дома"
            "summer", "yaz" -> "Лето"
            "discovery", "discover", "keşif" -> "Открытия"
            "essentials", "eskimeyenler" -> "Классика жанра"
            "soul & funk", "soul and funk", "soul ve funk" -> "Соул и фанк"
            "folk & singer-songwriter", "folk and singer-songwriter", "folk ve şarkıcı-söz yazarı" -> "Фолк и авторская песня"
            "films/games", "film/games", "soundtracks", "movies & series", "film & tv", "filmler ve diziler" -> "Фильмы и игры"
            "animation", "animasyon" -> "Анимация"
            "african music", "african", "afrika müziği" -> "Африканская музыка"
            "arabic music", "arabic", "arap müziği" -> "Арабская музыка"
            "asian music", "asian", "asya müziği" -> "Азиатская музыка"
            "indian music", "indian", "hint müziği" -> "Индийская музыка"
            "latin music", "latin", "latin müziği" -> "Латино"
            "caribbean music", "caribbean", "karayip müziği" -> "Карибская музыка"
            "brazilian music", "brazilian", "brezilya müziği" -> "Бразильская музыка"
            "french music", "french", "fransız müziği" -> "Французская музыка"
            "japanese music", "japanese", "japon müziği" -> "Японская музыка"
            "turkish music", "turkish", "türkçe müzik" -> "Турецкая музыка"
            "world", "world music", "dünya müziği" -> "Музыка мира"
            "love", "aşk" -> "Любовь"
            "happy", "mutlu" -> "Радость"
            "rock" -> "Рок"
            "pop" -> "Поп"
            "hip-hop", "hip hop", "rap" -> "Хип-хоп"
            "metal" -> "Метал"
            "country" -> "Кантри"
            "reggae" -> "Регги"
            "blues" -> "Блюз"
            "lo-fi", "lofi" -> "Lo-Fi"
            else -> trimmed
        }
    }
    return trimmed
}

/**
 * Resolves active [SonataStrings] from [appLanguage] and the current device [systemLocale].
 */
fun resolveSonataStrings(
    appLanguage: AppLanguage,
    systemLocale: Locale = Locale.getDefault(),
): SonataStrings = when (appLanguage) {
    AppLanguage.ENGLISH -> EnglishSonataStrings
    AppLanguage.TURKISH -> TurkishSonataStrings
    AppLanguage.RUSSIAN -> RussianSonataStrings
    AppLanguage.SYSTEM -> {
        when (systemLocale.language.lowercase(Locale.ROOT)) {
            "tr" -> TurkishSonataStrings
            "ru" -> RussianSonataStrings
            else -> EnglishSonataStrings
        }
    }
}

@Volatile
private var cachedAppLanguage: AppLanguage? = null

/**
 * Updates the in-memory [AppLanguage] cache so [resolveAppSonataStrings] avoids main-thread
 * SharedPreferences disk reads after initial load.
 */
fun updateCachedAppLanguage(appLanguage: AppLanguage) {
    cachedAppLanguage = appLanguage
}

/**
 * Resolves the active [SonataStrings] from the cached [AppLanguage] (falling back to
 * persisted `sonata_preferences` once on cold start) and the current device locale.
 */
fun resolveAppSonataStrings(context: Context): SonataStrings {
    val cached = cachedAppLanguage
    if (cached != null) {
        return resolveSonataStrings(cached)
    }
    val rawLang = runCatching {
        context.applicationContext
            .getSharedPreferences("sonata_preferences", Context.MODE_PRIVATE)
            .getString("app_language", null)
    }.getOrNull()
    val appLanguage = rawLang
        ?.let { name -> AppLanguage.entries.firstOrNull { it.name == name } }
        ?: AppLanguage.SYSTEM
    cachedAppLanguage = appLanguage
    return resolveSonataStrings(appLanguage)
}

/**
 * Shared active [SonataStrings] resolver for background components without direct Compose access.
 */
object SonataStringsResolver {
    @Volatile
    private var provider: (() -> SonataStrings)? = null

    fun registerProvider(stringsProvider: () -> SonataStrings) {
        provider = stringsProvider
    }

    fun clearProvider() {
        provider = null
    }

    fun current(): SonataStrings =
        provider?.invoke() ?: resolveSonataStrings(AppLanguage.SYSTEM)
}

val LocalSonataStrings = staticCompositionLocalOf { EnglishSonataStrings }
