package dev.sonata.android

import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.BeatThisVadAnalysisResult
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.PendingDiscoveryRef
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.ReplayGainMetadata
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SonataEngineGateway
import dev.sonata.android.data.emptyExtensionsSnapshot
import dev.sonata.android.data.emptyInstalledExtension
import dev.sonata.android.data.pureKotlinCanonicalTrackKey
import kotlinx.coroutines.CancellationException
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidActiveProviderState
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidAudioQualityTier
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidDeduplicateResult
import uniffi.sonata_android.AndroidExploreFeed
import uniffi.sonata_android.AndroidExtensionActionResult
import uniffi.sonata_android.AndroidExtensionCatalog
import uniffi.sonata_android.AndroidExtensionLogEntry
import uniffi.sonata_android.AndroidExtensionMaintenanceReport
import uniffi.sonata_android.AndroidExtensionRoleKind
import uniffi.sonata_android.AndroidExtensionRoles
import uniffi.sonata_android.AndroidExtensionSettingEntry
import uniffi.sonata_android.AndroidExtensionsSnapshot
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidInstalledExtension
import uniffi.sonata_android.AndroidIntroOutroAndRms
import uniffi.sonata_android.AndroidJioSaavnStream
import uniffi.sonata_android.AndroidJsCipherSolver
import uniffi.sonata_android.AndroidLastFmConfig
import uniffi.sonata_android.AndroidListenBrainzConfig
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidMoodChip
import uniffi.sonata_android.AndroidMotionMedia
import uniffi.sonata_android.AndroidMusicVideoCandidate
import uniffi.sonata_android.AndroidPendingExtensionVerification
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidProviderCapabilities
import uniffi.sonata_android.AndroidResolvedMusicVideo
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidScrobbleCheckResult
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidServerAlbum
import uniffi.sonata_android.AndroidServerHealthReport
import uniffi.sonata_android.AndroidServerLibrary
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSearchResult
import uniffi.sonata_android.AndroidServerSpeedTestReport
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTidalDeviceAuthPollOutcome
import uniffi.sonata_android.AndroidTidalDeviceAuthSession
import uniffi.sonata_android.AndroidTidalPkceAuthStart
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidTrackAnalysis
import uniffi.sonata_android.AndroidClapAnalysis
import uniffi.sonata_android.AndroidHfModelStatus
import uniffi.sonata_android.AndroidHfUpdateResult
import uniffi.sonata_android.AndroidModelAnalysisCounts
import uniffi.sonata_android.AndroidSonataMel
import uniffi.sonata_android.AndroidTasteClusterSummary
import uniffi.sonata_android.AndroidTransitionPlan
import uniffi.sonata_android.AndroidUpdateInfo
import uniffi.sonata_android.AndroidWebDavListing
import java.util.concurrent.atomic.AtomicInteger

data class RecordedEndlessRadioCall(
    val seedVideoIds: List<String>,
    val playlistId: String?,
    val excludeVideoIds: List<String>,
    val preferredArtists: List<String>,
)

data class RecordedListeningStatCall(
    val trackId: String,
    val sourceTag: String,
    val playedSecs: ULong,
    val playedAtUnix: ULong?,
)

data class RecordedAutomixPlanCall(
    val automixEnabled: Boolean,
    val configuredCrossfadeSecs: UByte,
    val videoMode: Boolean,
    val audioExclusive: Boolean,
    val repeatMode: UByte,
    val shuffle: Boolean,
    val currentIndex: UInt?,
    val nextIndex: UInt?,
    val currentTrackId: String?,
    val nextTrackId: String?,
    val outgoingDurationSecs: Double,
    val incomingDurationSecs: Double?,
    val outgoingAnalysis: AndroidTrackAnalysis?,
    val incomingAnalysis: AndroidTrackAnalysis?,
)

private fun defaultCapabilities() = AndroidProviderCapabilities(
    supportsMusicVideo = true,
    supportsRemoteHistory = true,
    supportsDislikes = true,
    supportsPlaylistCoverUpload = true,
    supportsExplicitSwitch = true,
    supportsMoodChips = true,
    supportsRadioMixes = true,
)

internal class FakeCatalogAuthGateway : CatalogAuthGateway {
    var signedIn: Boolean = false
    var accountProfile: AndroidAccountProfile? =
        AndroidAccountProfile("Test User", "test@sonata.dev", "@test", null)
    var providerState = AndroidActiveProviderState(
        activeProvider = AndroidCatalogProvider.YOU_TUBE_MUSIC,
        capabilities = defaultCapabilities(),
        accounts = emptyList(),
    )

    val setLanguageCalls = mutableListOf<String>()
    val setAudioQualityCalls = mutableListOf<AndroidAudioQualityTier>()
    val reportedPlaybacks = mutableListOf<Triple<String, String?, ULong?>>()
    val endlessRadioCalls = mutableListOf<RecordedEndlessRadioCall>()
    val cancelledSearchCount = AtomicInteger(0)

    var setLanguageHandler: (suspend (String) -> Unit)? = null
    var searchSongsHandler: (suspend (String) -> List<AndroidTrack>)? = null
    var fetchLibraryPlaylistsHandler: (suspend () -> List<AndroidPlaylist>)? = null
    var fetchCollectionTracksHandler: (suspend (String) -> List<AndroidTrack>)? = null
    var resolveExplicitCounterpartHandler: (suspend (AndroidTrack) -> AndroidTrack?)? = null
    var fetchRadioQueueHandler: (suspend (String) -> List<AndroidTrack>)? = null
    var fetchEndlessRadioQueueHandler: (suspend (List<String>, String?, List<String>, List<String>) -> List<AndroidTrack>)? = null

    override fun setJsCipherSolver(solver: AndroidJsCipherSolver) = Unit

    override fun isSignedIn(): Boolean = signedIn

    override fun getActiveProviderState(): AndroidActiveProviderState = providerState

    override fun startTidalPkceAuth(): AndroidTidalPkceAuthStart = AndroidTidalPkceAuthStart(
        authorizeUrl = "https://example.invalid/tidal",
        codeVerifier = "verifier",
        redirectUri = "sonata://callback",
        clientUniqueKey = "key",
    )

    override suspend fun setActiveProvider(provider: AndroidCatalogProvider): AndroidActiveProviderState {
        providerState = providerState.copy(activeProvider = provider)
        return providerState
    }

    override suspend fun signOutProvider(provider: AndroidCatalogProvider): AndroidActiveProviderState =
        providerState

    override suspend fun completeTidalPkceAuth(
        redirectUrlOrCode: String,
        codeVerifier: String,
        clientUniqueKey: String,
    ): AndroidAccountProfile {
        signedIn = true
        providerState = providerState.copy(activeProvider = AndroidCatalogProvider.TIDAL)
        return requireNotNull(accountProfile)
    }

    override suspend fun startTidalDeviceAuth(): AndroidTidalDeviceAuthSession =
        AndroidTidalDeviceAuthSession("dev", "USER", "https://example.invalid", "https://example.invalid", 300uL, 5uL)

    override suspend fun pollTidalDeviceAuth(deviceCode: String): AndroidTidalDeviceAuthPollOutcome =
        AndroidTidalDeviceAuthPollOutcome.Pending

    override suspend fun signInQobuzCredentials(
        emailOrUsername: String,
        password: String,
    ): AndroidAccountProfile {
        signedIn = true
        providerState = providerState.copy(activeProvider = AndroidCatalogProvider.QOBUZ)
        return requireNotNull(accountProfile)
    }

    override suspend fun signInQobuzToken(userAuthToken: String): AndroidAccountProfile {
        signedIn = true
        providerState = providerState.copy(activeProvider = AndroidCatalogProvider.QOBUZ)
        return requireNotNull(accountProfile)
    }

    override suspend fun signInDeezerArl(arl: String): AndroidAccountProfile {
        signedIn = true
        providerState = providerState.copy(activeProvider = AndroidCatalogProvider.DEEZER)
        return requireNotNull(accountProfile)
    }

    override suspend fun warmCipherSolver(): Boolean = true

    override suspend fun getCachedAccountProfile(): AndroidAccountProfile? =
        if (signedIn) accountProfile else null

    override suspend fun getCachedLibraryPlaylists(): List<AndroidPlaylist> = emptyList()

    override suspend fun setYtmCookieHeader(cookieHeader: String): AndroidAccountProfile? {
        signedIn = cookieHeader.isNotBlank()
        return if (signedIn) accountProfile else null
    }

    override suspend fun getAccountProfile(): AndroidAccountProfile? =
        if (signedIn) accountProfile else null

    override suspend fun signOut() {
        signedIn = false
    }

    override suspend fun fetchLibraryPlaylists(): List<AndroidPlaylist> =
        fetchLibraryPlaylistsHandler?.invoke() ?: emptyList()

    override suspend fun fetchHomeFeed(): List<AndroidHomeShelf> = emptyList()

    override suspend fun setLanguage(languageCode: String) {
        setLanguageCalls.add(languageCode)
        setLanguageHandler?.invoke(languageCode)
    }

    override suspend fun setAudioQuality(tier: AndroidAudioQualityTier) {
        setAudioQualityCalls.add(tier)
    }

    override suspend fun fetchExploreFeed(): AndroidExploreFeed = AndroidExploreFeed(emptyList(), emptyList())

    override suspend fun fetchMoodCategory(browseId: String, params: String): List<AndroidHomeShelf> = emptyList()

    override suspend fun fetchHomeMoodChips(): List<AndroidMoodChip> = emptyList()

    override suspend fun fetchHomeMoodFeed(params: String?): List<AndroidHomeShelf> = emptyList()

    var searchCatalogHandler: (suspend (String) -> AndroidHomeShelf)? = null

    override suspend fun searchCatalog(query: String): AndroidHomeShelf =
        searchCatalogHandler?.invoke(query) ?: AndroidHomeShelf(query, searchSongs(query), emptyList())

    override suspend fun searchSongs(query: String): List<AndroidTrack> {
        return try {
            searchSongsHandler?.invoke(query) ?: emptyList()
        } catch (ce: CancellationException) {
            cancelledSearchCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun fetchCollectionTracks(browseId: String): List<AndroidTrack> =
        fetchCollectionTracksHandler?.invoke(browseId) ?: emptyList()

    override suspend fun fetchArtistPage(browseId: String): AndroidArtistPage = AndroidArtistPage(
        id = browseId,
        name = "",
        subtitle = "",
        subscribers = null,
        thumbnailUrl = null,
        shufflePlaylistId = null,
        radioPlaylistId = null,
        latestRelease = null,
        popularTracks = emptyList(),
        releases = emptyList(),
        relatedArtists = emptyList(),
    )

    override suspend fun resolveArtistBrowseId(name: String): String? = null

    override suspend fun fetchArtistByName(name: String): AndroidArtistPage = fetchArtistPage(name)

    override suspend fun resolveAlbumBrowseId(albumName: String, artistName: String): String? = null

    override suspend fun fetchRadioMixes(): List<AndroidHomeShelf> = emptyList()

    override suspend fun fetchListeningHistory(): List<AndroidTrack> = emptyList()

    override suspend fun removeFromListeningHistory(videoId: String): Boolean = false

    override suspend fun resolveExplicitCounterpart(track: AndroidTrack): AndroidTrack? =
        resolveExplicitCounterpartHandler?.invoke(track)

    override suspend fun fetchRadioQueue(videoId: String): List<AndroidTrack> =
        fetchRadioQueueHandler?.invoke(videoId) ?: emptyList()

    override suspend fun fetchEndlessRadioQueue(
        seedVideoIds: List<String>,
        playlistId: String?,
        excludeVideoIds: List<String>,
        preferredArtists: List<String>,
    ): List<AndroidTrack> {
        endlessRadioCalls.add(
            RecordedEndlessRadioCall(
                seedVideoIds = seedVideoIds,
                playlistId = playlistId,
                excludeVideoIds = excludeVideoIds,
                preferredArtists = preferredArtists,
            ),
        )
        return fetchEndlessRadioQueueHandler?.invoke(seedVideoIds, playlistId, excludeVideoIds, preferredArtists)
            ?: emptyList()
    }

    override suspend fun setLikeStatus(videoId: String, liked: Boolean) = Unit

    override suspend fun setDislikeStatus(videoId: String, disliked: Boolean) = Unit

    override suspend fun setArtistSubscription(channelId: String, subscribed: Boolean) = Unit

    override suspend fun reportPlayback(videoId: String, playlistId: String?, durationSecs: ULong?) {
        reportedPlaybacks.add(Triple(videoId, playlistId, durationSecs))
    }

    override suspend fun addTracksToPlaylist(playlistId: String, videoIds: List<String>) = Unit

    override suspend fun removeTrackFromPlaylist(playlistId: String, videoId: String, setVideoId: String?) = Unit

    override suspend fun createPlaylist(title: String, description: String, videoIds: List<String>): String = "pl-stub"

    override suspend fun setPlaylistSaved(playlistId: String, saved: Boolean) = Unit

    override suspend fun editPlaylistMetadata(
        playlistId: String,
        title: String?,
        description: String?,
        privacy: String?,
    ) = Unit

    override suspend fun deletePlaylist(playlistId: String) = Unit

    override suspend fun uploadPlaylistCover(playlistId: String, imageBytes: ByteArray, mimeType: String) = Unit
}

internal class FakeMediaStreamGateway : MediaStreamGateway {
    val cancelledResolveCount = AtomicInteger(0)
    val cancelledRecoveryCount = AtomicInteger(0)
    val cancelledUpgradeCount = AtomicInteger(0)
    val cancelledLyricsCount = AtomicInteger(0)
    val cancelledMotionCount = AtomicInteger(0)
    val losslessDownloadCalls = mutableListOf<Pair<String, Boolean>>()
    val resolvedMotionRequests = mutableListOf<Triple<String, String?, String?>>()

    var resolveStreamHandler: (suspend (AndroidTrack) -> AndroidResolvedStream)? = null
    var resolveRecoveryHandler: (suspend (AndroidTrack) -> AndroidResolvedStream)? = null
    var resolveLosslessDownloadHandler: (suspend (AndroidTrack, Boolean) -> AndroidResolvedStream?)? = null
    var resolveHifiUpgradeHandler: (suspend (AndroidTrack, AndroidResolvedStream) -> AndroidResolvedStream?)? = null
    var readReplayGainTagsHandler: (suspend (String) -> ReplayGainMetadata?)? = null
    var fetchLyricsHandler: (suspend (AndroidTrack) -> List<AndroidLyricLine>)? = null
    var searchJiosaavnHandler: (suspend (String, UInt) -> List<AndroidTrack>)? = null
    var resolveJiosaavnByIdHandler: (suspend (String) -> AndroidJioSaavnStream?)? = null
    var findJiosaavnUpgradeHandler: (suspend (AndroidTrack, UInt) -> AndroidJioSaavnStream?)? = null
    var resolveMotionMediaHandler: (suspend (AndroidTrack, String?, String?) -> AndroidMotionMedia?)? = null

    override suspend fun resolveStream(track: AndroidTrack): AndroidResolvedStream {
        return try {
            resolveStreamHandler?.invoke(track)
                ?: AndroidResolvedStream("https://example.invalid/${track.id}.m4a", "OPUS", emptyList())
        } catch (ce: CancellationException) {
            cancelledResolveCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun resolveRecovery(track: AndroidTrack): AndroidResolvedStream {
        return try {
            resolveRecoveryHandler?.invoke(track)
                ?: AndroidResolvedStream("https://example.invalid/${track.id}-recovered.m4a", "OPUS", emptyList())
        } catch (ce: CancellationException) {
            cancelledRecoveryCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun resolveLosslessDownload(
        track: AndroidTrack,
        allowOpus: Boolean,
    ): AndroidResolvedStream? {
        losslessDownloadCalls.add(track.id to allowOpus)
        return resolveLosslessDownloadHandler?.invoke(track, allowOpus)
    }

    override suspend fun resolveHifiUpgrade(
        track: AndroidTrack,
        current: AndroidResolvedStream,
    ): AndroidResolvedStream? {
        return try {
            resolveHifiUpgradeHandler?.invoke(track, current)
        } catch (ce: CancellationException) {
            cancelledUpgradeCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun readReplayGainTags(filePath: String): ReplayGainMetadata? =
        readReplayGainTagsHandler?.invoke(filePath)

    override suspend fun fetchLyrics(track: AndroidTrack): List<AndroidLyricLine> {
        return try {
            fetchLyricsHandler?.invoke(track) ?: emptyList()
        } catch (ce: CancellationException) {
            cancelledLyricsCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun fetchServerLyrics(track: AndroidTrack): List<AndroidLyricLine> = emptyList()

    override suspend fun clearLyricsCache() = Unit

    override suspend fun searchJiosaavn(query: String, limit: UInt): List<AndroidTrack> =
        searchJiosaavnHandler?.invoke(query, limit) ?: emptyList()

    override suspend fun resolveJiosaavnById(rawId: String): AndroidJioSaavnStream? =
        resolveJiosaavnByIdHandler?.invoke(rawId)

    override suspend fun findJiosaavnUpgrade(track: AndroidTrack, currentBitrateKbps: UInt): AndroidJioSaavnStream? =
        findJiosaavnUpgradeHandler?.invoke(track, currentBitrateKbps)

    override suspend fun resolveMotionMedia(
        track: AndroidTrack,
        storefront: String?,
        countryCode: String?,
    ): AndroidMotionMedia? {
        resolvedMotionRequests.add(Triple(track.id, storefront, countryCode))
        return try {
            resolveMotionMediaHandler?.invoke(track, storefront, countryCode)
        } catch (ce: CancellationException) {
            cancelledMotionCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun resolveMusicVideoCandidate(track: AndroidTrack): AndroidMusicVideoCandidate? = null

    override suspend fun resolveMusicVideoStreams(videoId: String): AndroidResolvedMusicVideo =
        AndroidResolvedMusicVideo(videoId, emptyList(), null, "", emptyList())
}

internal class FakeServersGateway : ServersGateway {
    var servers = listOf<AndroidServerProfile>()
    val deletedIds = mutableListOf<String>()
    val probedServerIds = mutableListOf<String>()
    val speedTestedServerIds = mutableListOf<String>()

    var upsertServerHandler: (suspend (AndroidServerProfile) -> List<AndroidServerProfile>)? = null
    var deleteServerHandler: (suspend (String) -> List<AndroidServerProfile>)? = null
    var setServerEnabledHandler: (suspend (String, Boolean) -> List<AndroidServerProfile>)? = null
    var testServerConnectionHandler: (suspend (AndroidServerProfile) -> String)? = null
    var listServerLibrariesHandler: (suspend (String) -> List<AndroidServerLibrary>)? = null
    var listServerArtistsHandler: (suspend (String, String?) -> List<AndroidHomeCard>)? = null
    var listServerAlbumsHandler: (suspend (String, String?, String?) -> List<AndroidHomeCard>)? = null
    var getServerAlbumHandler: (suspend (String) -> AndroidServerAlbum)? = null
    var listServerPlaylistsHandler: (suspend (String) -> List<AndroidPlaylist>)? = null
    var getServerPlaylistTracksHandler: (suspend (String) -> List<AndroidTrack>)? = null
    var browseWebdavFolderHandler: (suspend (String, String?) -> AndroidWebDavListing)? = null
    var searchServerHandler: (suspend (String, String, UInt) -> AndroidServerSearchResult)? = null
    var searchAllServersHandler: (suspend (String, UInt) -> AndroidServerSearchResult)? = null
    var probeServerHealthHandler: (suspend (String) -> AndroidServerHealthReport)? = null
    var runServerSpeedTestHandler: (suspend (String) -> AndroidServerSpeedTestReport)? = null

    override suspend fun listServers(): List<AndroidServerProfile> = servers

    override suspend fun upsertServer(profile: AndroidServerProfile): List<AndroidServerProfile> =
        upsertServerHandler?.invoke(profile) ?: servers

    override suspend fun deleteServer(serverId: String): List<AndroidServerProfile> {
        deletedIds.add(serverId)
        return deleteServerHandler?.invoke(serverId) ?: servers.filterNot { it.id == serverId }
    }

    override suspend fun setServerEnabled(serverId: String, enabled: Boolean): List<AndroidServerProfile> =
        setServerEnabledHandler?.invoke(serverId, enabled) ?: servers

    override suspend fun testServerConnection(profile: AndroidServerProfile): String =
        testServerConnectionHandler?.invoke(profile) ?: "Connected to ${profile.name}"

    override suspend fun listServerLibraries(serverId: String): List<AndroidServerLibrary> =
        listServerLibrariesHandler?.invoke(serverId) ?: emptyList()

    override suspend fun listServerArtists(serverId: String, libraryId: String?): List<AndroidHomeCard> =
        listServerArtistsHandler?.invoke(serverId, libraryId) ?: emptyList()

    override suspend fun listServerAlbums(
        serverId: String,
        libraryId: String?,
        artistId: String?,
    ): List<AndroidHomeCard> = listServerAlbumsHandler?.invoke(serverId, libraryId, artistId) ?: emptyList()

    override suspend fun getServerAlbum(albumId: String): AndroidServerAlbum =
        getServerAlbumHandler?.invoke(albumId)
            ?: AndroidServerAlbum(albumId, "", "", null, null, emptyList())

    override suspend fun listServerPlaylists(serverId: String): List<AndroidPlaylist> =
        listServerPlaylistsHandler?.invoke(serverId) ?: emptyList()

    override suspend fun getServerPlaylistTracks(playlistId: String): List<AndroidTrack> =
        getServerPlaylistTracksHandler?.invoke(playlistId) ?: emptyList()

    override suspend fun browseWebdavFolder(serverId: String, folderPath: String?): AndroidWebDavListing =
        browseWebdavFolderHandler?.invoke(serverId, folderPath) ?: AndroidWebDavListing(emptyList(), emptyList())

    override suspend fun searchServer(serverId: String, query: String, limit: UInt): AndroidServerSearchResult =
        searchServerHandler?.invoke(serverId, query, limit)
            ?: AndroidServerSearchResult(emptyList(), emptyList(), emptyList(), emptyList())

    override suspend fun searchAllServers(query: String, limitPerServer: UInt): AndroidServerSearchResult =
        searchAllServersHandler?.invoke(query, limitPerServer)
            ?: AndroidServerSearchResult(emptyList(), emptyList(), emptyList(), emptyList())

    override suspend fun probeServerHealth(serverId: String): AndroidServerHealthReport {
        probedServerIds.add(serverId)
        return probeServerHealthHandler?.invoke(serverId)
            ?: AndroidServerHealthReport(alive = true, latencyMs = 12u, message = "OK")
    }

    override suspend fun runServerSpeedTest(serverId: String): AndroidServerSpeedTestReport {
        speedTestedServerIds.add(serverId)
        return runServerSpeedTestHandler?.invoke(serverId)
            ?: AndroidServerSpeedTestReport(alive = true, latencyMs = 12u, downloadMbps = 50.0, bytesTested = 524288u, sampleNote = "OK")
    }
}

internal class FakePersonalStatsGateway : PersonalStatsGateway {
    var personalPlaylists = listOf<AndroidPersonalPlaylist>()
    val cancelledPlaylistIoCount = AtomicInteger(0)
    val recordedStats = mutableListOf<RecordedListeningStatCall>()
    val queriedWindows = mutableListOf<AndroidStatsWindow>()
    val ytmAttributionLog = mutableListOf<String>()

    var createPersonalPlaylistHandler: (suspend (String) -> AndroidPersonalPlaylist)? = null
    var renamePersonalPlaylistHandler: (suspend (String, String) -> AndroidPersonalPlaylist)? = null
    var deletePersonalPlaylistHandler: (suspend (String) -> Boolean)? = null
    var addTrackToPersonalPlaylistHandler: (suspend (String, AndroidTrack) -> AndroidPersonalPlaylist)? = null
    var removeTrackFromPersonalPlaylistHandler: (suspend (String, String) -> AndroidPersonalPlaylist)? = null
    var reorderPersonalPlaylistTrackHandler: (suspend (String, Int, Int) -> AndroidPersonalPlaylist)? = null
    var exportPlaylistM3u8Handler: (suspend (String, List<AndroidTrack>) -> String)? = null
    var exportPlaylistJsonHandler: (suspend (String, List<AndroidTrack>) -> String)? = null
    var importPersonalPlaylistHandler: (suspend (String, String) -> AndroidPersonalPlaylist)? = null
    var deduplicatePersonalPlaylistHandler: (suspend (String) -> AndroidDeduplicateResult)? = null
    var attributePersonalTrackHandler: (suspend (AndroidTrack) -> String?)? = null
    var queryListeningStatsHandler: (suspend (AndroidStatsWindow) -> AndroidStatsSummary)? = null
    var scrobbleConfig = AndroidScrobbleConfig(
        lastfm = AndroidLastFmConfig(false, "", "", "", ""),
        listenbrainz = AndroidListenBrainzConfig(false, "", ""),
    )

    override suspend fun listPersonalPlaylists(): List<AndroidPersonalPlaylist> = personalPlaylists

    override suspend fun createPersonalPlaylist(name: String): AndroidPersonalPlaylist =
        createPersonalPlaylistHandler?.invoke(name)
            ?: AndroidPersonalPlaylist("personal:stub", name, emptyList(), 0u, 0u)

    override suspend fun renamePersonalPlaylist(playlistId: String, newName: String): AndroidPersonalPlaylist =
        renamePersonalPlaylistHandler?.invoke(playlistId, newName)
            ?: AndroidPersonalPlaylist(playlistId, newName, emptyList(), 0u, 0u)

    override suspend fun deletePersonalPlaylist(playlistId: String): Boolean =
        deletePersonalPlaylistHandler?.invoke(playlistId) ?: true

    override suspend fun addTrackToPersonalPlaylist(
        playlistId: String,
        track: AndroidTrack,
    ): AndroidPersonalPlaylist = addTrackToPersonalPlaylistHandler?.invoke(playlistId, track)
        ?: AndroidPersonalPlaylist(playlistId, "Stub", listOf(track), 0u, 0u)

    override suspend fun removeTrackFromPersonalPlaylist(
        playlistId: String,
        trackId: String,
    ): AndroidPersonalPlaylist = removeTrackFromPersonalPlaylistHandler?.invoke(playlistId, trackId)
        ?: AndroidPersonalPlaylist(playlistId, "Stub", emptyList(), 0u, 0u)

    override suspend fun reorderPersonalPlaylistTrack(
        playlistId: String,
        fromIndex: Int,
        toIndex: Int,
    ): AndroidPersonalPlaylist = reorderPersonalPlaylistTrackHandler?.invoke(playlistId, fromIndex, toIndex)
        ?: AndroidPersonalPlaylist(playlistId, "Stub", emptyList(), 0u, 0u)

    override suspend fun exportPlaylistM3u8(name: String, tracks: List<AndroidTrack>): String {
        return try {
            exportPlaylistM3u8Handler?.invoke(name, tracks) ?: "#EXTM3U\n#PLAYLIST:$name\n"
        } catch (ce: CancellationException) {
            cancelledPlaylistIoCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun exportPlaylistJson(name: String, tracks: List<AndroidTrack>): String {
        return try {
            exportPlaylistJsonHandler?.invoke(name, tracks) ?: """{"version":1,"name":"$name","tracks":[]}"""
        } catch (ce: CancellationException) {
            cancelledPlaylistIoCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun importPersonalPlaylist(content: String, fallbackName: String): AndroidPersonalPlaylist {
        return try {
            importPersonalPlaylistHandler?.invoke(content, fallbackName)
                ?: AndroidPersonalPlaylist("personal:imported", fallbackName, emptyList(), 0u, 0u)
        } catch (ce: CancellationException) {
            cancelledPlaylistIoCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun deduplicatePersonalPlaylist(playlistId: String): AndroidDeduplicateResult {
        return try {
            deduplicatePersonalPlaylistHandler?.invoke(playlistId)
                ?: AndroidDeduplicateResult(AndroidPersonalPlaylist(playlistId, "Stub", emptyList(), 0u, 0u), 0u)
        } catch (ce: CancellationException) {
            cancelledPlaylistIoCount.incrementAndGet()
            throw ce
        }
    }

    override suspend fun attributePersonalTrackToYtm(track: AndroidTrack): String? {
        val attributedId = attributePersonalTrackHandler?.invoke(track)
        if (attributedId != null) {
            ytmAttributionLog.add(attributedId)
        }
        return attributedId
    }

    override suspend fun getScrobbleConfig(): AndroidScrobbleConfig = scrobbleConfig

    override suspend fun saveScrobbleConfig(config: AndroidScrobbleConfig): AndroidScrobbleConfig {
        scrobbleConfig = config
        return config
    }

    var verifyListenBrainzHandler: (suspend (String, String) -> AndroidScrobbleCheckResult)? = null
    var verifyLastFmHandler: (suspend (String, String, String, String) -> AndroidScrobbleCheckResult)? = null

    override suspend fun verifyListenBrainz(token: String, username: String): AndroidScrobbleCheckResult =
        verifyListenBrainzHandler?.invoke(token, username)
            ?: AndroidScrobbleCheckResult(ok = true, service = "listenbrainz", username = username, message = "OK")

    override suspend fun verifyLastFm(
        apiKey: String,
        apiSecret: String,
        sessionKey: String,
        username: String,
    ): AndroidScrobbleCheckResult =
        verifyLastFmHandler?.invoke(apiKey, apiSecret, sessionKey, username)
            ?: AndroidScrobbleCheckResult(ok = true, service = "lastfm", username = username, message = "OK")

    override suspend fun scrobbleNowPlaying(track: AndroidTrack) = Unit

    override suspend fun scrobbleSubmit(track: AndroidTrack, timestampUnix: ULong?) = Unit

    override suspend fun recordListeningStat(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        playedAtUnix: ULong?,
    ) {
        recordedStats.add(RecordedListeningStatCall(track.id, sourceTag, playedSecs, playedAtUnix))
    }

    override suspend fun queryListeningStats(window: AndroidStatsWindow): AndroidStatsSummary {
        queriedWindows.add(window)
        return queryListeningStatsHandler?.invoke(window)
            ?: AndroidStatsSummary(0u, 0u, 0u, 0u, 0u, emptyList(), emptyList(), emptyList(), emptyList())
    }

    override suspend fun checkForUpdates(): AndroidUpdateInfo = checkForUpdatesForVersion("0.0.0")

    override suspend fun checkForUpdatesForVersion(currentVersion: String): AndroidUpdateInfo =
        AndroidUpdateInfo(currentVersion, currentVersion, false, "https://example.invalid", null, "")
}

internal class FakeAutomixGateway : AutomixGateway {
    var hfModelsStatus: List<AndroidHfModelStatus> = emptyList()
    var modelAnalysisCounts = AndroidModelAnalysisCounts(
        analyzedTrackCount = 0uL,
        clapCount = 0uL,
        discoveryCandidateCount = 0uL,
    )
    val cachedAnalyses = mutableMapOf<String, AndroidTrackAnalysis>()
    val savedAnalyses = LinkedHashMap<String, AndroidTrackAnalysis>()
    val planCalls = mutableListOf<RecordedAutomixPlanCall>()

    var hfModelsStatusHandler: (suspend (Boolean) -> List<AndroidHfModelStatus>)? = null
    var syncHfModelsHandler: (suspend (Boolean) -> List<AndroidHfUpdateResult>)? = null
    var downloadOrUpdateHfModelHandler: (suspend (String, Boolean) -> AndroidHfUpdateResult?)? = null
    var getCachedTrackAnalysisHandler: (suspend (String) -> AndroidTrackAnalysis?)? = null
    var sonataMelHandler: ((ByteArray) -> AndroidSonataMel)? = null
    var clapMelHandler: ((List<Float>, UInt) -> AndroidSonataMel)? = null
    var finishBeatThisVadHandler: (() -> BeatThisVadAnalysisResult)? = null
    var introOutroRmsHandler: ((ByteArray, List<Float>, Double) -> AndroidIntroOutroAndRms)? = null
    var planTransitionHandler: (suspend (RecordedAutomixPlanCall) -> AndroidTransitionPlan)? = null
    val savedClapEmbeddings = LinkedHashMap<String, AndroidClapAnalysis>()
    val savedClapCanonicalKeys = LinkedHashMap<String, String>()
    val savedAnalysisCanonicalKeys = LinkedHashMap<String, String>()
    val syncedLikedTracksBatches = mutableListOf<List<AndroidTrack>>()
    var tasteClusterSummary: AndroidTasteClusterSummary? = null
    val tasteClusterEvents = mutableListOf<Triple<String, String, ULong>>()
    val mixBanditRewards = mutableListOf<Pair<Long, Float>>()
    val recordedMixExposureEntries = mutableListOf<Pair<String, List<Pair<String, String>>>>()
    val recordedMixExposures = mutableListOf<Pair<String, List<String>>>()
    val syncedDiscoveryCandidates = mutableListOf<Pair<String, List<AndroidTrack>>>()
    var discoverySeeds: List<String> = emptyList()
    var pendingDiscoveryItems: List<PendingDiscoveryRef> = emptyList()
    var pendingDiscoveryCandidates: List<String> = emptyList()
    val resolvedDiscoveryCandidates = mutableListOf<Pair<String, String?>>()

    override fun canonicalTrackKey(title: String, artist: String): String =
        pureKotlinCanonicalTrackKey(title, artist)

    override suspend fun syncLikedTracksBatch(tracks: List<AndroidTrack>): UInt {
        syncedLikedTracksBatches.add(tracks)
        return tracks.size.toUInt()
    }

    override suspend fun getTasteClusterSummary(scope: String): AndroidTasteClusterSummary? =
        tasteClusterSummary

    override suspend fun updateTasteClusterFromEvent(
        trackId: String,
        outcome: String,
        playedSecs: ULong,
    ) {
        tasteClusterEvents.add(Triple(trackId, outcome, playedSecs))
    }

    override suspend fun updateMixBanditReward(
        clusterId: Long,
        reward: Float,
    ) {
        mixBanditRewards.add(clusterId to reward)
    }

    override suspend fun getHfModelsStatus(verifyHashes: Boolean): List<AndroidHfModelStatus> =
        hfModelsStatusHandler?.invoke(verifyHashes) ?: hfModelsStatus

    override suspend fun syncHfModels(force: Boolean): List<AndroidHfUpdateResult> =
        syncHfModelsHandler?.invoke(force) ?: emptyList()

    override suspend fun downloadOrUpdateHfModel(kind: String, force: Boolean): AndroidHfUpdateResult? =
        downloadOrUpdateHfModelHandler?.invoke(kind, force)

    override suspend fun getModelAnalysisCounts(): AndroidModelAnalysisCounts = modelAnalysisCounts

    override suspend fun getCachedTrackAnalysis(trackId: String): AndroidTrackAnalysis? =
        getCachedTrackAnalysisHandler?.invoke(trackId) ?: cachedAnalyses[trackId] ?: savedAnalyses[trackId]

    override suspend fun saveTrackAnalysis(analysis: AndroidTrackAnalysis) {
        savedAnalyses[analysis.trackId] = analysis
    }

    override suspend fun saveTrackAnalysisWithKey(analysis: AndroidTrackAnalysis, canonicalKey: String) {
        savedAnalyses[analysis.trackId] = analysis
        savedAnalysisCanonicalKeys[analysis.trackId] = canonicalKey
    }

    override suspend fun computeSonataMel(monoPcm22050Le: ByteArray): AndroidSonataMel =
        sonataMelHandler?.invoke(monoPcm22050Le) ?: AndroidSonataMel(0u, 128u, ByteArray(0))

    override suspend fun computeClapMelFeatures(pcmMono: List<Float>, sampleRate: UInt): AndroidSonataMel =
        clapMelHandler?.invoke(pcmMono, sampleRate) ?: AndroidSonataMel(0u, 64u, ByteArray(0))

    override suspend fun saveClapEmbedding(
        trackId: String,
        canonicalKey: String,
        analysis: AndroidClapAnalysis,
    ) {
        savedClapEmbeddings[trackId] = analysis
        savedClapCanonicalKeys[trackId] = canonicalKey
    }

    override suspend fun getClapEmbedding(trackId: String): AndroidClapAnalysis? =
        savedClapEmbeddings[trackId]

    override suspend fun finishBeatThisAndVadAnalysis(
        monoPcm22050Le: ByteArray,
        beatLogits: List<Float>,
        downbeatLogits: List<Float>,
        vadProbs: List<Float>,
        durationSecs: Double,
    ): BeatThisVadAnalysisResult =
        finishBeatThisVadHandler?.invoke() ?: error("finishBeatThisVadHandler not set")

    override suspend fun getDiscoverySeeds(): List<String> = discoverySeeds

    override suspend fun syncDiscoveryCandidates(candidates: List<AndroidTrack>, source: String): UInt {
        syncedDiscoveryCandidates.add(source to candidates)
        return candidates.size.toUInt()
    }

    override suspend fun listPendingDiscoveryItems(limit: UInt): List<PendingDiscoveryRef> =
        pendingDiscoveryItems.take(limit.toInt())

    override suspend fun listPendingDiscoveryCandidates(limit: UInt): List<String> =
        pendingDiscoveryCandidates.take(limit.toInt())

    override suspend fun markDiscoveryCandidateResolved(candidateId: String, trackId: String?) {
        resolvedDiscoveryCandidates.add(candidateId to trackId)
    }

    override suspend fun recordMixExposureEntries(mixId: String, entries: List<Pair<String, String>>) {
        recordedMixExposureEntries.add(mixId to entries)
    }

    override suspend fun recordMixExposure(mixId: String, trackIds: List<String>) {
        recordedMixExposures.add(mixId to trackIds)
    }

    override suspend fun computeIntroOutroAndRms(
        monoPcm22050Le: ByteArray,
        vocalActivity: List<Float>,
        durationSecs: Double,
    ): AndroidIntroOutroAndRms =
        introOutroRmsHandler?.invoke(monoPcm22050Le, vocalActivity, durationSecs)
            ?: AndroidIntroOutroAndRms(null, null, -14.0)

    override suspend fun planAutomixTransition(
        automixEnabled: Boolean,
        configuredCrossfadeSecs: UByte,
        videoMode: Boolean,
        audioExclusive: Boolean,
        repeatMode: UByte,
        shuffle: Boolean,
        currentIndex: UInt?,
        nextIndex: UInt?,
        currentTrack: AndroidTrack?,
        nextTrack: AndroidTrack?,
        outgoingDurationSecs: Double,
        incomingDurationSecs: Double?,
        outgoingAnalysis: AndroidTrackAnalysis?,
        incomingAnalysis: AndroidTrackAnalysis?,
    ): AndroidTransitionPlan {
        val call = RecordedAutomixPlanCall(
            automixEnabled = automixEnabled,
            configuredCrossfadeSecs = configuredCrossfadeSecs,
            videoMode = videoMode,
            audioExclusive = audioExclusive,
            repeatMode = repeatMode,
            shuffle = shuffle,
            currentIndex = currentIndex,
            nextIndex = nextIndex,
            currentTrackId = currentTrack?.id,
            nextTrackId = nextTrack?.id,
            outgoingDurationSecs = outgoingDurationSecs,
            incomingDurationSecs = incomingDurationSecs,
            outgoingAnalysis = outgoingAnalysis,
            incomingAnalysis = incomingAnalysis,
        )
        planCalls.add(call)
        return planTransitionHandler?.invoke(call) ?: AndroidTransitionPlan(
            kind = "plain_crossfade_fallback",
            outCueSecs = (outgoingDurationSecs - configuredCrossfadeSecs.toDouble()).coerceAtLeast(0.0),
            inCueSecs = 0.0,
            overlapSecs = configuredCrossfadeSecs.toDouble(),
            tempoRatio = 1.0,
            tempoRampStartRatio = 1.0,
            vocalClashAvoided = false,
            outBpm = null,
            inBpm = null,
            loopMixBars = null,
            loopStartSecs = null,
            loopEndSecs = null,
            outCamelotKey = null,
            inCamelotKey = null,
            harmonicCompatible = null,
            reason = "stub fallback",
        )
    }

}

internal fun makePendingVerification(
    extensionId: String = "ext",
    authUrl: String = "https://auth.example/challenge",
    callbackUrl: String = "sonata://session-grant?state=expected",
    state: String = "expected",
    createdAtSecs: ULong = 1_700_000_000uL,
    scope: String = "scope",
    revision: ULong = 1uL,
): AndroidPendingExtensionVerification = AndroidPendingExtensionVerification(
    extensionId = extensionId,
    authUrl = authUrl,
    callbackUrl = callbackUrl,
    state = state,
    createdAtSecs = createdAtSecs,
    scope = scope,
    revision = revision,
)

internal fun makeInstalledExtension(
    id: String,
    displayName: String = id,
    enabled: Boolean = true,
    requiresSignedSession: Boolean = false,
    sessionPresent: Boolean = false,
    sessionAuthenticated: Boolean = false,
    pendingAuthUrl: String? = null,
    roles: AndroidExtensionRoles = AndroidExtensionRoles(
        metadata = true,
        download = true,
        lyrics = false,
        enrichment = true,
        urlHandler = false,
    ),
): AndroidInstalledExtension = emptyInstalledExtension(id).copy(
    displayName = displayName,
    version = "1.0.0",
    enabled = enabled,
    roles = roles,
    requiresSignedSession = requiresSignedSession,
    sessionPresent = sessionPresent,
    sessionAuthenticated = sessionAuthenticated,
    pendingAuthUrl = pendingAuthUrl,
)

internal class FakeExtensionsGateway : ExtensionsGateway {
    var pendingVerification: AndroidPendingExtensionVerification? = null
    var snapshot: AndroidExtensionsSnapshot = emptyExtensionsSnapshot()
    var logs: List<AndroidExtensionLogEntry> = emptyList()
    var pendingVerificationHandler: (suspend (String?) -> AndroidPendingExtensionVerification?)? = null
    var startVerificationHandler: (suspend (String) -> AndroidPendingExtensionVerification?)? = null
    var completeGrantHandler: (suspend (String, String) -> AndroidExtensionsSnapshot)? = null
    var maintainSessionsHandler: (suspend (Boolean, Boolean) -> AndroidExtensionMaintenanceReport)? = null
    var runActionHandler: (suspend (String, String) -> AndroidExtensionActionResult)? = null
    var searchHandler: (suspend (String, String, String?, UInt) -> List<AndroidTrack>)? = null

    val completeGrantCalls = mutableListOf<Pair<String, String>>()
    val maintainSessionCalls = mutableListOf<Pair<Boolean, Boolean>>()
    val startVerificationCalls = mutableListOf<String>()

    override suspend fun extensionsSnapshot(): AndroidExtensionsSnapshot = snapshot

    override suspend fun extensionsUninstall(extId: String): AndroidExtensionsSnapshot {
        snapshot = snapshot.copy(installed = snapshot.installed.filterNot { it.id == extId })
        return snapshot
    }

    override suspend fun extensionsUpdateConfig(
        extId: String,
        enabled: Boolean,
        roles: AndroidExtensionRoles,
        selectedQuality: String?,
        settings: List<AndroidExtensionSettingEntry>,
    ): AndroidInstalledExtension {
        val current = snapshot.installed.firstOrNull { it.id == extId } ?: emptyInstalledExtension(extId)
        val mergedSettings = current.settings.associateBy { it.key }.toMutableMap()
        settings.forEach { mergedSettings[it.key] = it }
        val updated = current.copy(
            enabled = enabled,
            roles = roles,
            selectedQuality = selectedQuality,
            settings = mergedSettings.values.toList(),
        )
        snapshot = snapshot.copy(
            installed = snapshot.installed.map { if (it.id == extId) updated else it },
        )
        return updated
    }

    override suspend fun extensionsSetPriority(
        kind: AndroidExtensionRoleKind,
        orderedIds: List<String>,
    ): AndroidExtensionsSnapshot {
        snapshot = when (kind) {
            AndroidExtensionRoleKind.METADATA -> snapshot.copy(metadataPriority = orderedIds)
            AndroidExtensionRoleKind.STREAM -> snapshot.copy(streamPriority = orderedIds)
            AndroidExtensionRoleKind.LYRICS -> snapshot.copy(lyricsPriority = orderedIds)
        }
        return snapshot
    }

    override suspend fun extensionsSetAllowLocalNetwork(allow: Boolean): AndroidExtensionsSnapshot {
        snapshot = snapshot.copy(allowLocalNetwork = allow)
        return snapshot
    }

    override suspend fun extensionsRunAction(extId: String, action: String): AndroidExtensionActionResult =
        runActionHandler?.invoke(extId, action)
            ?: AndroidExtensionActionResult(ok = true, message = "OK", summary = "OK", detailJson = null)

    override suspend fun extensionsSearch(
        extId: String,
        query: String,
        filter: String?,
        limit: UInt,
    ): List<AndroidTrack> = searchHandler?.invoke(extId, query, filter, limit) ?: emptyList()

    override suspend fun extensionsStartVerification(extId: String): AndroidPendingExtensionVerification? {
        startVerificationCalls.add(extId)
        return startVerificationHandler?.invoke(extId)
            ?: pendingVerification?.takeIf { it.extensionId == extId }
    }

    override suspend fun extensionsPendingVerification(extId: String?): AndroidPendingExtensionVerification? =
        pendingVerificationHandler?.invoke(extId)
            ?: pendingVerification?.takeIf { extId == null || it.extensionId == extId }

    override suspend fun extensionsCompleteGrant(extId: String, grantOrUrl: String): AndroidExtensionsSnapshot {
        completeGrantCalls.add(extId to grantOrUrl)
        return completeGrantHandler?.invoke(extId, grantOrUrl) ?: snapshot
    }

    override suspend fun extensionsClearSession(extId: String): AndroidExtensionsSnapshot {
        snapshot = snapshot.copy(
            installed = snapshot.installed.map {
                if (it.id == extId) {
                    it.copy(
                        sessionPresent = false,
                        sessionAuthenticated = false,
                        sessionExpiresAt = null,
                        pendingAuthUrl = null,
                    )
                } else {
                    it
                }
            },
        )
        return snapshot
    }

    override suspend fun extensionsMaintainSessions(
        allowInteractive: Boolean,
        canOfferInteractive: Boolean,
    ): AndroidExtensionMaintenanceReport {
        maintainSessionCalls.add(allowInteractive to canOfferInteractive)
        return maintainSessionsHandler?.invoke(allowInteractive, canOfferInteractive)
            ?: AndroidExtensionMaintenanceReport(
                hasSignedSessionExtension = snapshot.installed.any { it.enabled && it.requiresSignedSession },
                pendingVerification = if (allowInteractive && canOfferInteractive) pendingVerification else null,
                refreshedIds = emptyList(),
                failedIds = emptyList(),
            )
    }

    override suspend fun extensionsLogs(): List<AndroidExtensionLogEntry> = logs

    override suspend fun extensionsClearLogs() {
        logs = emptyList()
    }
}

internal class TestCompositeEngineGateway(
    val catalogAuth: FakeCatalogAuthGateway = FakeCatalogAuthGateway(),
    val media: FakeMediaStreamGateway = FakeMediaStreamGateway(),
    val servers: FakeServersGateway = FakeServersGateway(),
    val personalStats: FakePersonalStatsGateway = FakePersonalStatsGateway(),
    val automix: FakeAutomixGateway = FakeAutomixGateway(),
    val extensions: FakeExtensionsGateway = FakeExtensionsGateway(),
) : SonataEngineGateway,
    CatalogAuthGateway by catalogAuth,
    MediaStreamGateway by media,
    ServersGateway by servers,
    PersonalStatsGateway by personalStats,
    AutomixGateway by automix,
    ExtensionsGateway by extensions
