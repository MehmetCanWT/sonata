package dev.sonata.android.data

import kotlinx.coroutines.CancellationException
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidActiveProviderState
import uniffi.sonata_android.AndroidAlbumStat
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidArtistStat
import uniffi.sonata_android.AndroidAudioQualityTier
import uniffi.sonata_android.AndroidAutomixModelsStatus
import uniffi.sonata_android.AndroidBeatThisMel
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidDecodedBeats
import uniffi.sonata_android.AndroidDeduplicateResult
import uniffi.sonata_android.AndroidExploreFeed
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidIntroOutroAndRms
import uniffi.sonata_android.AndroidJioSaavnStream
import uniffi.sonata_android.AndroidJsCipherSolver
import uniffi.sonata_android.AndroidLastFmConfig
import uniffi.sonata_android.AndroidListenBrainzConfig
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidLyricsProviderResult
import uniffi.sonata_android.AndroidMoodCategory
import uniffi.sonata_android.AndroidMoodChip
import uniffi.sonata_android.AndroidMotionMedia
import uniffi.sonata_android.AndroidMusicVideoCandidate
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidProviderAccountStatus
import uniffi.sonata_android.AndroidProviderCapabilities
import uniffi.sonata_android.AndroidReplayGain
import uniffi.sonata_android.AndroidResolvedMusicVideo
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidServerAlbum
import uniffi.sonata_android.AndroidServerHealthReport
import uniffi.sonata_android.AndroidServerLibrary
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSearchResult
import uniffi.sonata_android.AndroidServerSpeedTestReport
import uniffi.sonata_android.AndroidSourceStat
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTidalDeviceAuthPollOutcome
import uniffi.sonata_android.AndroidTidalDeviceAuthSession
import uniffi.sonata_android.AndroidTidalPkceAuthStart
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidTrackAnalysis
import uniffi.sonata_android.AndroidTrackStat
import uniffi.sonata_android.AndroidTransitionPlan
import uniffi.sonata_android.AndroidUmxhqStft
import uniffi.sonata_android.AndroidUpdateInfo
import uniffi.sonata_android.AndroidWebDavListing
import uniffi.sonata_android.SonataAndroidEngine

/**
 * ReplayGain track/album gain (dB) and peak values read from local/offline audio file tags.
 */
data class ReplayGainMetadata(
    val trackGainDb: Float? = null,
    val albumGainDb: Float? = null,
    val trackPeak: Float? = null,
    val albumPeak: Float? = null,
)

/**
 * Coroutine-safe equivalent of [runCatching] that always rethrows [CancellationException] so
 * cancelling a coroutine propagates immediately to UniFFI futures and never writes stale state.
 */
internal inline fun <T> runSuspendCatching(block: () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }
}

/**
 * Testable Android boundary over the native UniFFI [SonataAndroidEngine].
 *
 * Only tiny memory-only operations ([isSignedIn], [setJsCipherSolver]) remain synchronous;
 * every network, resolver, session, and disk/SQLite operation is a cancellable `suspend` call.
 */
interface SonataEngineGateway {
    fun setJsCipherSolver(solver: AndroidJsCipherSolver)
    fun isSignedIn(): Boolean
    fun getActiveProviderState(): AndroidActiveProviderState
    fun startTidalPkceAuth(): AndroidTidalPkceAuthStart

    suspend fun setActiveProvider(provider: AndroidCatalogProvider): AndroidActiveProviderState
    suspend fun signOutProvider(provider: AndroidCatalogProvider): AndroidActiveProviderState
    suspend fun completeTidalPkceAuth(
        redirectUrlOrCode: String,
        codeVerifier: String,
        clientUniqueKey: String,
    ): AndroidAccountProfile
    suspend fun startTidalDeviceAuth(): AndroidTidalDeviceAuthSession
    suspend fun pollTidalDeviceAuth(deviceCode: String): AndroidTidalDeviceAuthPollOutcome
    suspend fun signInQobuzCredentials(
        emailOrUsername: String,
        password: String,
    ): AndroidAccountProfile
    suspend fun signInQobuzToken(userAuthToken: String): AndroidAccountProfile
    suspend fun signInDeezerArl(arl: String): AndroidAccountProfile

    suspend fun warmCipherSolver(): Boolean
    suspend fun getCachedAccountProfile(): AndroidAccountProfile?
    suspend fun getCachedLibraryPlaylists(): List<AndroidPlaylist>
    suspend fun setYtmCookieHeader(cookieHeader: String): AndroidAccountProfile?
    suspend fun getAccountProfile(): AndroidAccountProfile?
    suspend fun signOut()

    suspend fun fetchLibraryPlaylists(): List<AndroidPlaylist>
    suspend fun fetchSavedAlbums(): List<AndroidHomeCard> = emptyList()
    suspend fun fetchFollowedArtists(): List<AndroidHomeCard> = emptyList()
    suspend fun fetchHomeFeed(): List<AndroidHomeShelf>
    suspend fun setLanguage(languageCode: String)
    suspend fun setAudioQuality(tier: AndroidAudioQualityTier)
    suspend fun fetchExploreFeed(): AndroidExploreFeed
    suspend fun fetchMoodCategory(browseId: String, params: String): List<AndroidHomeShelf>
    suspend fun fetchHomeMoodChips(): List<AndroidMoodChip>
    suspend fun fetchHomeMoodFeed(params: String?): List<AndroidHomeShelf>
    suspend fun searchSongs(query: String): List<AndroidTrack>
    suspend fun fetchCollectionTracks(browseId: String): List<AndroidTrack>
    suspend fun fetchArtistPage(browseId: String): AndroidArtistPage
    suspend fun resolveArtistBrowseId(name: String): String?
    suspend fun fetchArtistByName(name: String): AndroidArtistPage
    suspend fun resolveAlbumBrowseId(albumName: String, artistName: String): String?
    suspend fun fetchRadioMixes(): List<AndroidHomeShelf>
    suspend fun fetchListeningHistory(): List<AndroidTrack>
    suspend fun removeFromListeningHistory(videoId: String): Boolean
    suspend fun resolveExplicitCounterpart(track: AndroidTrack): AndroidTrack?
    suspend fun fetchRadioQueue(videoId: String): List<AndroidTrack>
    suspend fun fetchEndlessRadioQueue(
        seedVideoIds: List<String>,
        playlistId: String?,
        excludeVideoIds: List<String>,
        preferredArtists: List<String>,
    ): List<AndroidTrack>

    suspend fun setLikeStatus(videoId: String, liked: Boolean)
    suspend fun setDislikeStatus(videoId: String, disliked: Boolean)
    suspend fun setArtistSubscription(channelId: String, subscribed: Boolean)
    suspend fun reportPlayback(videoId: String, playlistId: String?, durationSecs: ULong?)
    suspend fun addTracksToPlaylist(playlistId: String, videoIds: List<String>)
    suspend fun removeTrackFromPlaylist(playlistId: String, videoId: String, setVideoId: String? = null)
    suspend fun createPlaylist(title: String, description: String, videoIds: List<String>): String
    suspend fun setPlaylistSaved(playlistId: String, saved: Boolean)
    suspend fun editPlaylistMetadata(
        playlistId: String,
        title: String?,
        description: String?,
        privacy: String?,
    )
    suspend fun deletePlaylist(playlistId: String)
    suspend fun uploadPlaylistCover(
        playlistId: String,
        imageBytes: ByteArray,
        mimeType: String,
    )

    suspend fun resolveStream(track: AndroidTrack): AndroidResolvedStream
    suspend fun resolveRecovery(track: AndroidTrack): AndroidResolvedStream
    suspend fun resolveLosslessDownload(track: AndroidTrack, allowOpus: Boolean): AndroidResolvedStream?
    suspend fun resolveHifiUpgrade(
        track: AndroidTrack,
        current: AndroidResolvedStream,
    ): AndroidResolvedStream?
    suspend fun readReplayGainTags(filePath: String): ReplayGainMetadata?

    suspend fun fetchLyrics(track: AndroidTrack): List<AndroidLyricLine>
    suspend fun fetchAllLyrics(track: AndroidTrack): List<AndroidLyricsProviderResult> = emptyList()
    suspend fun fetchServerLyrics(track: AndroidTrack): List<AndroidLyricLine>
    suspend fun clearLyricsCache()
    suspend fun checkForUpdates(): AndroidUpdateInfo
    suspend fun checkForUpdatesForVersion(currentVersion: String): AndroidUpdateInfo

    suspend fun searchJiosaavn(query: String, limit: UInt): List<AndroidTrack>
    suspend fun resolveJiosaavnById(rawId: String): AndroidJioSaavnStream?
    suspend fun findJiosaavnUpgrade(
        track: AndroidTrack,
        currentBitrateKbps: UInt,
    ): AndroidJioSaavnStream?
    suspend fun resolveMotionMedia(
        track: AndroidTrack,
        storefront: String?,
        countryCode: String?,
    ): AndroidMotionMedia?
    suspend fun resolveMusicVideoCandidate(track: AndroidTrack): AndroidMusicVideoCandidate?
    suspend fun resolveMusicVideoStreams(videoId: String): AndroidResolvedMusicVideo

    suspend fun listServers(): List<AndroidServerProfile>
    suspend fun upsertServer(profile: AndroidServerProfile): List<AndroidServerProfile>
    suspend fun deleteServer(serverId: String): List<AndroidServerProfile>
    suspend fun setServerEnabled(serverId: String, enabled: Boolean): List<AndroidServerProfile>
    suspend fun testServerConnection(profile: AndroidServerProfile): String
    suspend fun listServerLibraries(serverId: String): List<AndroidServerLibrary>
    suspend fun listServerArtists(serverId: String, libraryId: String?): List<uniffi.sonata_android.AndroidHomeCard>
    suspend fun listServerAlbums(
        serverId: String,
        libraryId: String?,
        artistId: String?,
    ): List<uniffi.sonata_android.AndroidHomeCard>
    suspend fun getServerAlbum(albumId: String): AndroidServerAlbum
    suspend fun listServerPlaylists(serverId: String): List<AndroidPlaylist>
    suspend fun getServerPlaylistTracks(playlistId: String): List<AndroidTrack>
    suspend fun browseWebdavFolder(serverId: String, folderPath: String?): AndroidWebDavListing
    suspend fun searchServer(serverId: String, query: String, limit: UInt): AndroidServerSearchResult
    suspend fun searchAllServers(query: String, limitPerServer: UInt): AndroidServerSearchResult
    suspend fun probeServerHealth(serverId: String): AndroidServerHealthReport
    suspend fun runServerSpeedTest(serverId: String): AndroidServerSpeedTestReport

    suspend fun listPersonalPlaylists(): List<AndroidPersonalPlaylist>
    suspend fun createPersonalPlaylist(name: String): AndroidPersonalPlaylist
    suspend fun renamePersonalPlaylist(playlistId: String, newName: String): AndroidPersonalPlaylist
    suspend fun deletePersonalPlaylist(playlistId: String): Boolean
    suspend fun addTrackToPersonalPlaylist(playlistId: String, track: AndroidTrack): AndroidPersonalPlaylist
    suspend fun removeTrackFromPersonalPlaylist(playlistId: String, trackId: String): AndroidPersonalPlaylist
    suspend fun reorderPersonalPlaylistTrack(
        playlistId: String,
        fromIndex: Int,
        toIndex: Int,
    ): AndroidPersonalPlaylist
    suspend fun exportPlaylistM3u8(name: String, tracks: List<AndroidTrack>): String
    suspend fun exportPlaylistJson(name: String, tracks: List<AndroidTrack>): String
    suspend fun importPersonalPlaylist(content: String, fallbackName: String): AndroidPersonalPlaylist
    suspend fun deduplicatePersonalPlaylist(playlistId: String): AndroidDeduplicateResult

    suspend fun attributePersonalTrackToYtm(track: AndroidTrack): String?

    suspend fun getScrobbleConfig(): AndroidScrobbleConfig
    suspend fun saveScrobbleConfig(config: AndroidScrobbleConfig): AndroidScrobbleConfig
    suspend fun scrobbleNowPlaying(track: AndroidTrack)
    suspend fun scrobbleSubmit(track: AndroidTrack, timestampUnix: ULong?)

    suspend fun recordListeningStat(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        playedAtUnix: ULong?,
    )
    suspend fun queryListeningStats(window: AndroidStatsWindow): AndroidStatsSummary

    suspend fun automixModelsStatus(): AndroidAutomixModelsStatus
    suspend fun downloadAutomixModels(): AndroidAutomixModelsStatus
    suspend fun deleteAutomixModels(): AndroidAutomixModelsStatus
    suspend fun getCachedTrackAnalysis(trackId: String): AndroidTrackAnalysis?
    suspend fun saveTrackAnalysis(analysis: AndroidTrackAnalysis)
    suspend fun computeBeatThisMel(monoPcm22050Le: ByteArray): AndroidBeatThisMel
    suspend fun decodeBeatThisActivations(
        beatLogits: List<Float>,
        downbeatLogits: List<Float>,
    ): AndroidDecodedBeats
    suspend fun computeUmxhqStftMag(stereoPcm44100Le: ByteArray): AndroidUmxhqStft
    suspend fun computeVocalActivityEnvelope(
        mixMagLe: ByteArray,
        vocalsMagLe: ByteArray,
        frames: UInt,
        channels: UInt,
        freqBins: UInt,
        hopSecs: Double,
    ): List<Float>
    suspend fun computeIntroOutroAndRms(
        monoPcm22050Le: ByteArray,
        vocalActivity: List<Float>,
        durationSecs: Double,
    ): AndroidIntroOutroAndRms
    suspend fun planAutomixTransition(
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
    ): AndroidTransitionPlan

    suspend fun extensionsSnapshotJson(): String = """{"registries":[],"installed":[],"streamPriority":[],"lyricsPriority":[],"metadataPriority":[],"allowLocalNetwork":false}"""
    suspend fun extensionsAddRegistryJson(url: String, name: String?): String = """{"version":1,"updated_at":"","extensions":[]}"""
    suspend fun extensionsRemoveRegistryJson(url: String): String = extensionsSnapshotJson()
    suspend fun extensionsFetchRegistryJson(url: String): String = """{"version":1,"updated_at":"","extensions":[]}"""
    suspend fun extensionsInstallFromRegistryJson(registryUrl: String, extId: String): String = "{}"
    suspend fun extensionsInstallFromBytesJson(bytes: ByteArray): String = "{}"
    suspend fun extensionsUninstallJson(extId: String): String = extensionsSnapshotJson()
    suspend fun extensionsUpdateConfigJson(
        extId: String,
        enabled: Boolean,
        rolesJson: String,
        selectedQuality: String?,
        settingsJson: String,
    ): String = "{}"
    suspend fun extensionsSetPriorityJson(kind: String, orderedIds: List<String>): String = extensionsSnapshotJson()
    suspend fun extensionsSetAllowLocalNetworkJson(allow: Boolean): String = extensionsSnapshotJson()
    suspend fun extensionsRunActionJson(extId: String, action: String): String = "null"
    suspend fun extensionsSearch(extId: String, query: String, filter: String?, limit: UInt): List<AndroidTrack> = emptyList()
    suspend fun extensionsStartVerificationJson(extId: String): String = "null"
    suspend fun extensionsPendingVerificationJson(extId: String?): String = "null"
    suspend fun extensionsCompleteGrantJson(extId: String, grantOrUrl: String): String = extensionsSnapshotJson()
    suspend fun extensionsClearSessionJson(extId: String): String = extensionsSnapshotJson()
    suspend fun extensionsLogsJson(): String = "[]"
    suspend fun extensionsClearLogs() {}
}

/** Production [SonataEngineGateway] backed directly by UniFFI async [SonataAndroidEngine]. */
class NativeSonataEngineGateway(
    private val engine: SonataAndroidEngine,
) : SonataEngineGateway {
    override fun setJsCipherSolver(solver: AndroidJsCipherSolver) = engine.setJsCipherSolver(solver)

    override fun isSignedIn(): Boolean = engine.isSignedIn()

    override fun getActiveProviderState(): AndroidActiveProviderState =
        engine.getActiveProviderState()

    override fun startTidalPkceAuth(): AndroidTidalPkceAuthStart =
        engine.startTidalPkceAuth()

    override suspend fun setActiveProvider(
        provider: AndroidCatalogProvider,
    ): AndroidActiveProviderState = engine.setActiveProvider(provider)

    override suspend fun signOutProvider(
        provider: AndroidCatalogProvider,
    ): AndroidActiveProviderState = engine.signOutProvider(provider)

    override suspend fun completeTidalPkceAuth(
        redirectUrlOrCode: String,
        codeVerifier: String,
        clientUniqueKey: String,
    ): AndroidAccountProfile = engine.completeTidalPkceAuth(
        redirectUrlOrCode = redirectUrlOrCode,
        codeVerifier = codeVerifier,
        clientUniqueKey = clientUniqueKey,
    )

    override suspend fun startTidalDeviceAuth(): AndroidTidalDeviceAuthSession =
        engine.startTidalDeviceAuth()

    override suspend fun pollTidalDeviceAuth(deviceCode: String): AndroidTidalDeviceAuthPollOutcome =
        engine.pollTidalDeviceAuth(deviceCode)

    override suspend fun signInQobuzCredentials(
        emailOrUsername: String,
        password: String,
    ): AndroidAccountProfile = engine.signInQobuzCredentials(emailOrUsername, password)

    override suspend fun signInQobuzToken(userAuthToken: String): AndroidAccountProfile =
        engine.signInQobuzToken(userAuthToken)

    override suspend fun signInDeezerArl(arl: String): AndroidAccountProfile =
        engine.signInDeezerArl(arl)

    override suspend fun warmCipherSolver(): Boolean = engine.warmCipherSolver()

    override suspend fun getCachedAccountProfile(): AndroidAccountProfile? =
        engine.getCachedAccountProfile()

    override suspend fun getCachedLibraryPlaylists(): List<AndroidPlaylist> =
        engine.getCachedLibraryPlaylists()

    override suspend fun setYtmCookieHeader(cookieHeader: String): AndroidAccountProfile? =
        engine.setYtmCookieHeader(cookieHeader)

    override suspend fun getAccountProfile(): AndroidAccountProfile? = engine.getAccountProfile()

    override suspend fun signOut() = engine.signOut()

    override suspend fun fetchLibraryPlaylists(): List<AndroidPlaylist> =
        engine.fetchLibraryPlaylists()

    override suspend fun fetchSavedAlbums(): List<AndroidHomeCard> =
        engine.fetchSavedAlbums()

    override suspend fun fetchFollowedArtists(): List<AndroidHomeCard> =
        engine.fetchFollowedArtists()

    override suspend fun fetchHomeFeed(): List<AndroidHomeShelf> = engine.fetchHomeFeed()

    override suspend fun setLanguage(languageCode: String) = engine.setLanguage(languageCode)

    override suspend fun setAudioQuality(tier: AndroidAudioQualityTier) =
        engine.setAudioQuality(tier)

    override suspend fun fetchExploreFeed(): AndroidExploreFeed = engine.fetchExploreFeed()

    override suspend fun fetchMoodCategory(
        browseId: String,
        params: String,
    ): List<AndroidHomeShelf> = engine.fetchMoodCategory(browseId, params)

    override suspend fun fetchHomeMoodChips(): List<AndroidMoodChip> = engine.fetchHomeMoodChips()

    override suspend fun fetchHomeMoodFeed(params: String?): List<AndroidHomeShelf> =
        engine.fetchHomeMoodFeed(params)

    override suspend fun searchSongs(query: String): List<AndroidTrack> = engine.searchSongs(query)

    override suspend fun fetchCollectionTracks(browseId: String): List<AndroidTrack> =
        engine.fetchCollectionTracks(browseId)

    override suspend fun fetchArtistPage(browseId: String): AndroidArtistPage =
        engine.fetchArtistPage(browseId)

    override suspend fun resolveArtistBrowseId(name: String): String? =
        engine.resolveArtistBrowseId(name)

    override suspend fun fetchArtistByName(name: String): AndroidArtistPage =
        engine.fetchArtistByName(name)

    override suspend fun resolveAlbumBrowseId(albumName: String, artistName: String): String? =
        engine.resolveAlbumBrowseId(albumName, artistName)

    override suspend fun fetchRadioMixes(): List<AndroidHomeShelf> = engine.fetchRadioMixes()

    override suspend fun fetchListeningHistory(): List<AndroidTrack> =
        engine.fetchListeningHistory()

    override suspend fun removeFromListeningHistory(videoId: String): Boolean =
        engine.removeFromListeningHistory(videoId)

    override suspend fun resolveExplicitCounterpart(track: AndroidTrack): AndroidTrack? =
        engine.resolveExplicitCounterpart(track)

    override suspend fun fetchRadioQueue(videoId: String): List<AndroidTrack> =
        engine.fetchRadioQueue(videoId)

    override suspend fun fetchEndlessRadioQueue(
        seedVideoIds: List<String>,
        playlistId: String?,
        excludeVideoIds: List<String>,
        preferredArtists: List<String>,
    ): List<AndroidTrack> = engine.fetchEndlessRadioQueue(
        seedVideoIds = seedVideoIds,
        playlistId = playlistId,
        excludeVideoIds = excludeVideoIds,
        preferredArtists = preferredArtists,
    )

    override suspend fun setLikeStatus(videoId: String, liked: Boolean) =
        engine.setLikeStatus(videoId, liked)

    override suspend fun setDislikeStatus(videoId: String, disliked: Boolean) =
        engine.setDislikeStatus(videoId, disliked)

    override suspend fun setArtistSubscription(channelId: String, subscribed: Boolean) =
        engine.setArtistSubscription(channelId, subscribed)

    override suspend fun reportPlayback(
        videoId: String,
        playlistId: String?,
        durationSecs: ULong?,
    ) = engine.reportPlayback(videoId, playlistId, durationSecs)

    override suspend fun addTracksToPlaylist(playlistId: String, videoIds: List<String>) =
        engine.addTracksToPlaylist(playlistId, videoIds)

    override suspend fun removeTrackFromPlaylist(
        playlistId: String,
        videoId: String,
        setVideoId: String?,
    ) = engine.removeTrackFromPlaylist(playlistId, videoId, setVideoId)

    override suspend fun createPlaylist(
        title: String,
        description: String,
        videoIds: List<String>,
    ): String = engine.createPlaylist(title, description, videoIds)

    override suspend fun setPlaylistSaved(playlistId: String, saved: Boolean) =
        engine.setPlaylistSaved(playlistId, saved)

    override suspend fun editPlaylistMetadata(
        playlistId: String,
        title: String?,
        description: String?,
        privacy: String?,
    ) = engine.editPlaylistMetadata(playlistId, title, description, privacy)

    override suspend fun deletePlaylist(playlistId: String) =
        engine.deletePlaylist(playlistId)

    override suspend fun uploadPlaylistCover(
        playlistId: String,
        imageBytes: ByteArray,
        mimeType: String,
    ) = engine.uploadPlaylistCover(playlistId, imageBytes, mimeType)

    override suspend fun resolveStream(track: AndroidTrack): AndroidResolvedStream =
        engine.resolveStream(track)

    override suspend fun resolveRecovery(track: AndroidTrack): AndroidResolvedStream =
        engine.resolveRecovery(track)

    override suspend fun resolveLosslessDownload(track: AndroidTrack, allowOpus: Boolean): AndroidResolvedStream? =
        engine.resolveLosslessDownload(track, allowOpus)

    override suspend fun resolveHifiUpgrade(
        track: AndroidTrack,
        current: AndroidResolvedStream,
    ): AndroidResolvedStream? = engine.resolveHifiUpgrade(track, current)

    override suspend fun readReplayGainTags(filePath: String): ReplayGainMetadata? {
        if (filePath.isBlank()) return null
        val parsed: AndroidReplayGain = runSuspendCatching {
            engine.readReplaygainTags(filePath)
        }.getOrNull() ?: return null
        return ReplayGainMetadata(
            trackGainDb = parsed.trackGainDb,
            albumGainDb = parsed.albumGainDb,
            trackPeak = parsed.trackPeak,
            albumPeak = parsed.albumPeak,
        )
    }

    override suspend fun fetchLyrics(track: AndroidTrack): List<AndroidLyricLine> =
        engine.fetchLyrics(track)

    override suspend fun fetchAllLyrics(track: AndroidTrack): List<AndroidLyricsProviderResult> =
        engine.fetchAllLyrics(track)

    override suspend fun fetchServerLyrics(track: AndroidTrack): List<AndroidLyricLine> =
        engine.fetchServerLyrics(track)

    override suspend fun clearLyricsCache() = engine.clearLyricsCache()

    override suspend fun checkForUpdates(): AndroidUpdateInfo = engine.checkForUpdates()

    override suspend fun checkForUpdatesForVersion(currentVersion: String): AndroidUpdateInfo =
        engine.checkForUpdatesForVersion(currentVersion)

    override suspend fun searchJiosaavn(query: String, limit: UInt): List<AndroidTrack> =
        engine.searchJiosaavn(query, limit)

    override suspend fun resolveJiosaavnById(rawId: String): AndroidJioSaavnStream? =
        engine.resolveJiosaavnById(rawId)

    override suspend fun findJiosaavnUpgrade(
        track: AndroidTrack,
        currentBitrateKbps: UInt,
    ): AndroidJioSaavnStream? = engine.findJiosaavnUpgrade(track, currentBitrateKbps)

    override suspend fun resolveMotionMedia(
        track: AndroidTrack,
        storefront: String?,
        countryCode: String?,
    ): AndroidMotionMedia? = engine.resolveMotionMedia(track, storefront, countryCode)

    override suspend fun resolveMusicVideoCandidate(
        track: AndroidTrack,
    ): AndroidMusicVideoCandidate? = engine.resolveMusicVideoCandidate(track)

    override suspend fun resolveMusicVideoStreams(
        videoId: String,
    ): AndroidResolvedMusicVideo = engine.resolveMusicVideoStreams(videoId)

    override suspend fun listServers(): List<AndroidServerProfile> = engine.listServers()

    override suspend fun upsertServer(profile: AndroidServerProfile): List<AndroidServerProfile> =
        engine.upsertServer(profile)

    override suspend fun deleteServer(serverId: String): List<AndroidServerProfile> =
        engine.deleteServer(serverId)

    override suspend fun setServerEnabled(
        serverId: String,
        enabled: Boolean,
    ): List<AndroidServerProfile> = engine.setServerEnabled(serverId, enabled)

    override suspend fun testServerConnection(profile: AndroidServerProfile): String =
        engine.testServerConnection(profile)

    override suspend fun listServerLibraries(serverId: String): List<AndroidServerLibrary> =
        engine.listServerLibraries(serverId)

    override suspend fun listServerArtists(
        serverId: String,
        libraryId: String?,
    ): List<uniffi.sonata_android.AndroidHomeCard> = engine.listServerArtists(serverId, libraryId)

    override suspend fun listServerAlbums(
        serverId: String,
        libraryId: String?,
        artistId: String?,
    ): List<uniffi.sonata_android.AndroidHomeCard> =
        engine.listServerAlbums(serverId, libraryId, artistId)

    override suspend fun getServerAlbum(albumId: String): AndroidServerAlbum =
        engine.getServerAlbum(albumId)

    override suspend fun listServerPlaylists(serverId: String): List<AndroidPlaylist> =
        engine.listServerPlaylists(serverId)

    override suspend fun getServerPlaylistTracks(playlistId: String): List<AndroidTrack> =
        engine.getServerPlaylistTracks(playlistId)

    override suspend fun browseWebdavFolder(
        serverId: String,
        folderPath: String?,
    ): AndroidWebDavListing = engine.browseWebdavFolder(serverId, folderPath)

    override suspend fun searchServer(
        serverId: String,
        query: String,
        limit: UInt,
    ): AndroidServerSearchResult = engine.searchServer(serverId, query, limit)

    override suspend fun searchAllServers(
        query: String,
        limitPerServer: UInt,
    ): AndroidServerSearchResult = engine.searchAllServers(query, limitPerServer)

    override suspend fun probeServerHealth(serverId: String): AndroidServerHealthReport =
        engine.probeServerHealth(serverId)

    override suspend fun runServerSpeedTest(serverId: String): AndroidServerSpeedTestReport =
        engine.runServerSpeedTest(serverId)

    override suspend fun listPersonalPlaylists(): List<AndroidPersonalPlaylist> =
        engine.listPersonalPlaylists()

    override suspend fun createPersonalPlaylist(name: String): AndroidPersonalPlaylist =
        engine.createPersonalPlaylist(name)

    override suspend fun renamePersonalPlaylist(
        playlistId: String,
        newName: String,
    ): AndroidPersonalPlaylist = engine.renamePersonalPlaylist(playlistId, newName)

    override suspend fun deletePersonalPlaylist(playlistId: String): Boolean =
        engine.deletePersonalPlaylist(playlistId)

    override suspend fun addTrackToPersonalPlaylist(
        playlistId: String,
        track: AndroidTrack,
    ): AndroidPersonalPlaylist = engine.addTrackToPersonalPlaylist(playlistId, track)

    override suspend fun removeTrackFromPersonalPlaylist(
        playlistId: String,
        trackId: String,
    ): AndroidPersonalPlaylist = engine.removeTrackFromPersonalPlaylist(playlistId, trackId)

    override suspend fun reorderPersonalPlaylistTrack(
        playlistId: String,
        fromIndex: Int,
        toIndex: Int,
    ): AndroidPersonalPlaylist {
        require(fromIndex >= 0 && toIndex >= 0) { "Track reorder index cannot be negative" }
        return engine.reorderPersonalPlaylistTrack(
            playlistId = playlistId,
            fromIndex = fromIndex.toUInt(),
            toIndex = toIndex.toUInt(),
        )
    }

    override suspend fun exportPlaylistM3u8(
        name: String,
        tracks: List<AndroidTrack>,
    ): String = runSuspendCatching { engine.exportPlaylistM3u8(name, tracks) }.getOrThrow()

    override suspend fun exportPlaylistJson(
        name: String,
        tracks: List<AndroidTrack>,
    ): String = runSuspendCatching { engine.exportPlaylistJson(name, tracks) }.getOrThrow()

    override suspend fun importPersonalPlaylist(
        content: String,
        fallbackName: String,
    ): AndroidPersonalPlaylist =
        runSuspendCatching { engine.importPersonalPlaylist(content, fallbackName) }.getOrThrow()

    override suspend fun deduplicatePersonalPlaylist(
        playlistId: String,
    ): AndroidDeduplicateResult =
        runSuspendCatching { engine.deduplicatePersonalPlaylist(playlistId) }.getOrThrow()

    override suspend fun attributePersonalTrackToYtm(track: AndroidTrack): String? =
        engine.attributePersonalTrackToYtm(track)

    override suspend fun getScrobbleConfig(): AndroidScrobbleConfig =
        engine.getScrobbleConfig()

    override suspend fun saveScrobbleConfig(config: AndroidScrobbleConfig): AndroidScrobbleConfig =
        engine.saveScrobbleConfig(config)

    override suspend fun scrobbleNowPlaying(track: AndroidTrack) =
        engine.scrobbleNowPlaying(track)

    override suspend fun scrobbleSubmit(track: AndroidTrack, timestampUnix: ULong?) =
        engine.scrobbleSubmit(track, timestampUnix)

    override suspend fun recordListeningStat(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        playedAtUnix: ULong?,
    ) = engine.recordListeningStat(track, sourceTag, playedSecs, playedAtUnix)

    override suspend fun queryListeningStats(window: AndroidStatsWindow): AndroidStatsSummary =
        engine.queryListeningStats(window)

    override suspend fun automixModelsStatus(): AndroidAutomixModelsStatus =
        engine.automixModelsStatus()

    override suspend fun downloadAutomixModels(): AndroidAutomixModelsStatus =
        engine.downloadAutomixModels()

    override suspend fun deleteAutomixModels(): AndroidAutomixModelsStatus =
        engine.deleteAutomixModels()

    override suspend fun getCachedTrackAnalysis(trackId: String): AndroidTrackAnalysis? =
        engine.getCachedTrackAnalysis(trackId)

    override suspend fun saveTrackAnalysis(analysis: AndroidTrackAnalysis) =
        engine.saveTrackAnalysis(analysis)

    override suspend fun computeBeatThisMel(monoPcm22050Le: ByteArray): AndroidBeatThisMel =
        engine.computeBeatThisMel(monoPcm22050Le)

    override suspend fun decodeBeatThisActivations(
        beatLogits: List<Float>,
        downbeatLogits: List<Float>,
    ): AndroidDecodedBeats = engine.decodeBeatThisActivations(beatLogits, downbeatLogits)

    override suspend fun computeUmxhqStftMag(stereoPcm44100Le: ByteArray): AndroidUmxhqStft =
        engine.computeUmxhqStftMag(stereoPcm44100Le)

    override suspend fun computeVocalActivityEnvelope(
        mixMagLe: ByteArray,
        vocalsMagLe: ByteArray,
        frames: UInt,
        channels: UInt,
        freqBins: UInt,
        hopSecs: Double,
    ): List<Float> = engine.computeVocalActivityEnvelope(
        mixMagLe = mixMagLe,
        vocalsMagLe = vocalsMagLe,
        frames = frames,
        channels = channels,
        freqBins = freqBins,
        hopSecs = hopSecs,
    )

    override suspend fun computeIntroOutroAndRms(
        monoPcm22050Le: ByteArray,
        vocalActivity: List<Float>,
        durationSecs: Double,
    ): AndroidIntroOutroAndRms = engine.computeIntroOutroAndRms(
        monoPcm22050Le = monoPcm22050Le,
        vocalActivity = vocalActivity,
        durationSecs = durationSecs,
    )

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
    ): AndroidTransitionPlan = engine.planAutomixTransition(
        automixEnabled = automixEnabled,
        configuredCrossfadeSecs = configuredCrossfadeSecs,
        videoMode = videoMode,
        audioExclusive = audioExclusive,
        repeatMode = repeatMode,
        shuffle = shuffle,
        currentIndex = currentIndex,
        nextIndex = nextIndex,
        currentTrack = currentTrack,
        nextTrack = nextTrack,
        outgoingDurationSecs = outgoingDurationSecs,
        incomingDurationSecs = incomingDurationSecs,
        outgoingAnalysis = outgoingAnalysis,
        incomingAnalysis = incomingAnalysis,
    )

    override suspend fun extensionsSnapshotJson(): String = engine.extensionsSnapshotJson()

    override suspend fun extensionsAddRegistryJson(url: String, name: String?): String =
        engine.extensionsAddRegistryJson(url, name)

    override suspend fun extensionsRemoveRegistryJson(url: String): String =
        engine.extensionsRemoveRegistryJson(url)

    override suspend fun extensionsFetchRegistryJson(url: String): String =
        engine.extensionsFetchRegistryJson(url)

    override suspend fun extensionsInstallFromRegistryJson(registryUrl: String, extId: String): String =
        engine.extensionsInstallFromRegistryJson(registryUrl, extId)

    override suspend fun extensionsInstallFromBytesJson(bytes: ByteArray): String =
        engine.extensionsInstallFromBytesJson(bytes)

    override suspend fun extensionsUninstallJson(extId: String): String =
        engine.extensionsUninstallJson(extId)

    override suspend fun extensionsUpdateConfigJson(
        extId: String,
        enabled: Boolean,
        rolesJson: String,
        selectedQuality: String?,
        settingsJson: String,
    ): String = engine.extensionsUpdateConfigJson(extId, enabled, rolesJson, selectedQuality, settingsJson)

    override suspend fun extensionsSetPriorityJson(kind: String, orderedIds: List<String>): String =
        engine.extensionsSetPriorityJson(kind, orderedIds)

    override suspend fun extensionsSetAllowLocalNetworkJson(allow: Boolean): String =
        engine.extensionsSetAllowLocalNetworkJson(allow)

    override suspend fun extensionsRunActionJson(extId: String, action: String): String =
        engine.extensionsRunActionJson(extId, action)

    override suspend fun extensionsSearch(
        extId: String,
        query: String,
        filter: String?,
        limit: UInt,
    ): List<AndroidTrack> = engine.extensionsSearch(extId, query, filter, limit)

    override suspend fun extensionsStartVerificationJson(extId: String): String =
        engine.extensionsStartVerificationJson(extId)

    override suspend fun extensionsPendingVerificationJson(extId: String?): String =
        engine.extensionsPendingVerificationJson(extId)

    override suspend fun extensionsCompleteGrantJson(extId: String, grantOrUrl: String): String =
        engine.extensionsCompleteGrantJson(extId, grantOrUrl)

    override suspend fun extensionsClearSessionJson(extId: String): String =
        engine.extensionsClearSessionJson(extId)

    override suspend fun extensionsLogsJson(): String =
        engine.extensionsLogsJson()

    override suspend fun extensionsClearLogs() =
        engine.extensionsClearLogs()
}

fun AudioQualityTier.toAndroidAudioQualityTier(): AndroidAudioQualityTier = when (this) {
    AudioQualityTier.LOSSLESS -> AndroidAudioQualityTier.LOSSLESS
    AudioQualityTier.HIGH -> AndroidAudioQualityTier.HIGH
    AudioQualityTier.MEDIUM -> AndroidAudioQualityTier.MEDIUM
    AudioQualityTier.LOW -> AndroidAudioQualityTier.LOW
}
