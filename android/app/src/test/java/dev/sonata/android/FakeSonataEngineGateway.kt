package dev.sonata.android

import dev.sonata.android.data.MAX_PLAYLIST_IMPORT_BYTES
import dev.sonata.android.data.PlaylistImportTooLargeException
import dev.sonata.android.data.ReplayGainMetadata
import dev.sonata.android.data.SonataEngineGateway
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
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
import uniffi.sonata_android.AndroidResolvedMusicVideo
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidServerAlbum
import uniffi.sonata_android.AndroidServerHealthReport
import uniffi.sonata_android.AndroidServerKind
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Handwritten deterministic fake implementation of [SonataEngineGateway] for JVM coroutine tests.
 * Tracks cancellation counts so tests prove coroutine cancellation reaches the gateway boundary.
 */
class FakeSonataEngineGateway : SonataEngineGateway {
    var signedIn: Boolean = false
    var activeProvider: AndroidCatalogProvider = AndroidCatalogProvider.YOU_TUBE_MUSIC
    var tidalSignedIn: Boolean = false
    var qobuzSignedIn: Boolean = false
    var deezerSignedIn: Boolean = false
    var cipherSolver: AndroidJsCipherSolver? = null
    val reportPlaybackLog = mutableListOf<String>()
    val musicVideoProbeLog = mutableListOf<String>()

    val cancelledSearchCount = AtomicInteger(0)
    val cancelledLyricsCount = AtomicInteger(0)
    val cancelledResolveStreamCount = AtomicInteger(0)
    val cancelledRecoveryCount = AtomicInteger(0)
    val cancelledUpgradeCount = AtomicInteger(0)
    val cancelledJioSaavnCount = AtomicInteger(0)
    val cancelledMotionCount = AtomicInteger(0)
    val cancelledPlaylistIoCount = AtomicInteger(0)

    var searchHandler: suspend (String) -> List<AndroidTrack> = { emptyList() }
    var jioSaavnSearchHandler: suspend (String, UInt) -> List<AndroidTrack> = { _, _ -> emptyList() }
    var jioSaavnByIdHandler: suspend (String) -> AndroidJioSaavnStream? = { null }
    var jioSaavnUpgradeHandler: suspend (AndroidTrack, UInt) -> AndroidJioSaavnStream? = { _, _ -> null }
    var motionMediaHandler: suspend (AndroidTrack, String?, String?) -> AndroidMotionMedia? = { _, _, _ -> null }
    var lyricsHandler: suspend (AndroidTrack) -> List<AndroidLyricLine> = { emptyList() }
    var allLyricsHandler: (suspend (AndroidTrack) -> List<AndroidLyricsProviderResult>)? = null
    var resolveStreamHandler: suspend (AndroidTrack) -> AndroidResolvedStream = { track ->
        AndroidResolvedStream(
            url = "https://stream.test/${track.id}",
            badge = "OPUS 137kbps · HQ",
            headers = emptyList(),
        )
    }
    var resolveRecoveryHandler: suspend (AndroidTrack) -> AndroidResolvedStream = { track ->
        AndroidResolvedStream(
            url = "https://stream.test/recovered/${track.id}",
            badge = "OPUS 256kbps · Extreme",
            headers = emptyList(),
        )
    }
    var resolveLosslessDownloadHandler: suspend (AndroidTrack, Boolean) -> AndroidResolvedStream? = { _, _ -> null }
    var pendingVerificationJson: String? = null
    override suspend fun extensionsPendingVerificationJson(extId: String?): String = pendingVerificationJson ?: "null"
    var resolveHifiUpgradeHandler: suspend (AndroidTrack, AndroidResolvedStream) -> AndroidResolvedStream? =
        { _, _ -> null }
    var resolveExplicitCounterpartHandler: suspend (AndroidTrack) -> AndroidTrack? = { null }
    var homeFeedHandler: suspend () -> List<AndroidHomeShelf> = { emptyList() }
    var exploreFeedHandler: suspend () -> AndroidExploreFeed = {
        AndroidExploreFeed(shelves = emptyList(), moods = emptyList())
    }
    var moodCategoryHandler: suspend (String, String) -> List<AndroidHomeShelf> = { _, _ -> emptyList() }
    var homeMoodChipsHandler: suspend () -> List<AndroidMoodChip> = { emptyList() }
    var homeMoodFeedHandler: suspend (String?) -> List<AndroidHomeShelf> = { emptyList() }
    var playlistsHandler: suspend () -> List<AndroidPlaylist> = { emptyList() }
    var savedAlbumsHandler: suspend () -> List<AndroidHomeCard> = { emptyList() }
    var followedArtistsHandler: suspend () -> List<AndroidHomeCard> = { emptyList() }
    var lastLanguageCode: String? = null
    var lastAudioQualityTier: AndroidAudioQualityTier? = null

    override fun setJsCipherSolver(solver: AndroidJsCipherSolver) {
        cipherSolver = solver
    }

    override fun isSignedIn(): Boolean = when (activeProvider) {
        AndroidCatalogProvider.YOU_TUBE_MUSIC -> signedIn
        AndroidCatalogProvider.TIDAL -> tidalSignedIn
        AndroidCatalogProvider.QOBUZ -> qobuzSignedIn
        AndroidCatalogProvider.DEEZER -> deezerSignedIn
    }

    override fun getActiveProviderState(): AndroidActiveProviderState {
        val isYtm = activeProvider == AndroidCatalogProvider.YOU_TUBE_MUSIC
        return AndroidActiveProviderState(
            activeProvider = activeProvider,
            capabilities = AndroidProviderCapabilities(
                supportsMusicVideo = isYtm,
                supportsRemoteHistory = isYtm || activeProvider == AndroidCatalogProvider.DEEZER,
                supportsDislikes = isYtm,
                supportsPlaylistCoverUpload = isYtm,
                supportsExplicitSwitch = isYtm,
                supportsMoodChips = true,
                supportsRadioMixes = true,
            ),
            accounts = listOf(
                AndroidProviderAccountStatus(AndroidCatalogProvider.YOU_TUBE_MUSIC, signedIn, null),
                AndroidProviderAccountStatus(AndroidCatalogProvider.TIDAL, tidalSignedIn, null),
                AndroidProviderAccountStatus(AndroidCatalogProvider.QOBUZ, qobuzSignedIn, null),
                AndroidProviderAccountStatus(AndroidCatalogProvider.DEEZER, deezerSignedIn, null),
            ),
        )
    }

    override fun startTidalPkceAuth(): AndroidTidalPkceAuthStart = AndroidTidalPkceAuthStart(
        authorizeUrl = "https://login.tidal.com/authorize?fake=1",
        codeVerifier = "fake_verifier",
        redirectUri = "https://tidal.com/android/login/auth",
        clientUniqueKey = "deadbeef",
    )

    override suspend fun setActiveProvider(
        provider: AndroidCatalogProvider,
    ): AndroidActiveProviderState {
        activeProvider = provider
        return getActiveProviderState()
    }

    override suspend fun signOutProvider(
        provider: AndroidCatalogProvider,
    ): AndroidActiveProviderState {
        when (provider) {
            AndroidCatalogProvider.YOU_TUBE_MUSIC -> signedIn = false
            AndroidCatalogProvider.TIDAL -> tidalSignedIn = false
            AndroidCatalogProvider.QOBUZ -> qobuzSignedIn = false
            AndroidCatalogProvider.DEEZER -> deezerSignedIn = false
        }
        return getActiveProviderState()
    }

    override suspend fun completeTidalPkceAuth(
        redirectUrlOrCode: String,
        codeVerifier: String,
        clientUniqueKey: String,
    ): AndroidAccountProfile {
        tidalSignedIn = true
        activeProvider = AndroidCatalogProvider.TIDAL
        return AndroidAccountProfile("Tidal User", null, "@tidal", null)
    }

    override suspend fun startTidalDeviceAuth(): AndroidTidalDeviceAuthSession =
        AndroidTidalDeviceAuthSession(
            deviceCode = "dev_code",
            userCode = "ABCDE",
            verificationUri = "https://link.tidal.com",
            verificationUriComplete = "https://link.tidal.com/ABCDE",
            expiresInSecs = 300uL,
            intervalSecs = 2uL,
        )

    override suspend fun pollTidalDeviceAuth(deviceCode: String): AndroidTidalDeviceAuthPollOutcome =
        AndroidTidalDeviceAuthPollOutcome.Pending

    override suspend fun signInQobuzCredentials(
        emailOrUsername: String,
        password: String,
    ): AndroidAccountProfile {
        qobuzSignedIn = true
        activeProvider = AndroidCatalogProvider.QOBUZ
        return AndroidAccountProfile("Qobuz User", emailOrUsername, "Qobuz Studio", null)
    }

    override suspend fun signInQobuzToken(userAuthToken: String): AndroidAccountProfile {
        qobuzSignedIn = true
        activeProvider = AndroidCatalogProvider.QOBUZ
        return AndroidAccountProfile("Qobuz User", null, "Qobuz Studio", null)
    }

    override suspend fun signInDeezerArl(arl: String): AndroidAccountProfile {
        deezerSignedIn = true
        activeProvider = AndroidCatalogProvider.DEEZER
        return AndroidAccountProfile("Deezer User", null, "Deezer HiFi", null)
    }

    override suspend fun warmCipherSolver(): Boolean = true

    override suspend fun getCachedAccountProfile(): AndroidAccountProfile? = null

    override suspend fun getCachedLibraryPlaylists(): List<AndroidPlaylist> = emptyList()

    override suspend fun setYtmCookieHeader(cookieHeader: String): AndroidAccountProfile? {
        signedIn = true
        return null
    }

    override suspend fun getAccountProfile(): AndroidAccountProfile? = null

    override suspend fun signOut() {
        signedIn = false
    }

    override suspend fun fetchLibraryPlaylists(): List<AndroidPlaylist> = playlistsHandler()

    override suspend fun fetchSavedAlbums(): List<AndroidHomeCard> = savedAlbumsHandler()

    override suspend fun fetchFollowedArtists(): List<AndroidHomeCard> = followedArtistsHandler()

    override suspend fun fetchHomeFeed(): List<AndroidHomeShelf> = homeFeedHandler()

    override suspend fun setLanguage(languageCode: String) {
        lastLanguageCode = languageCode
    }

    override suspend fun setAudioQuality(tier: AndroidAudioQualityTier) {
        lastAudioQualityTier = tier
    }

    override suspend fun fetchExploreFeed(): AndroidExploreFeed = exploreFeedHandler()

    override suspend fun fetchMoodCategory(
        browseId: String,
        params: String,
    ): List<AndroidHomeShelf> = moodCategoryHandler(browseId, params)

    override suspend fun fetchHomeMoodChips(): List<AndroidMoodChip> = homeMoodChipsHandler()

    override suspend fun fetchHomeMoodFeed(params: String?): List<AndroidHomeShelf> =
        homeMoodFeedHandler(params)

    override suspend fun searchSongs(query: String): List<AndroidTrack> = try {
        searchHandler(query)
    } catch (ce: CancellationException) {
        cancelledSearchCount.incrementAndGet()
        throw ce
    }

    var collectionTracksHandler: suspend (String) -> List<AndroidTrack> = { emptyList() }
    var savedPlaylistsLog = mutableListOf<Pair<String, Boolean>>()

    override suspend fun fetchCollectionTracks(browseId: String): List<AndroidTrack> =
        collectionTracksHandler(browseId)

    override suspend fun fetchArtistPage(browseId: String): AndroidArtistPage {
        error("Stub fetchArtistPage not configured for $browseId")
    }

    override suspend fun resolveArtistBrowseId(name: String): String? = null

    override suspend fun fetchArtistByName(name: String): AndroidArtistPage {
        error("Stub fetchArtistByName not configured for $name")
    }

    override suspend fun resolveAlbumBrowseId(albumName: String, artistName: String): String? = null

    override suspend fun fetchRadioMixes(): List<AndroidHomeShelf> = emptyList()

    var listeningHistoryHandler: suspend () -> List<AndroidTrack> = { emptyList() }
    val removedListeningHistoryIds = mutableListOf<String>()

    override suspend fun fetchListeningHistory(): List<AndroidTrack> = listeningHistoryHandler()

    override suspend fun removeFromListeningHistory(videoId: String): Boolean {
        removedListeningHistoryIds.add(videoId)
        return true
    }

    override suspend fun resolveExplicitCounterpart(track: AndroidTrack): AndroidTrack? =
        resolveExplicitCounterpartHandler(track)

    var endlessRadioHandler: suspend (List<String>, String?, List<String>, List<String>) -> List<AndroidTrack> =
        { _, _, _, _ -> emptyList() }

    override suspend fun fetchRadioQueue(videoId: String): List<AndroidTrack> = emptyList()

    override suspend fun fetchEndlessRadioQueue(
        seedVideoIds: List<String>,
        playlistId: String?,
        excludeVideoIds: List<String>,
        preferredArtists: List<String>,
    ): List<AndroidTrack> = endlessRadioHandler(seedVideoIds, playlistId, excludeVideoIds, preferredArtists)

    val likedStatusLog = mutableListOf<Pair<String, Boolean>>()
    val dislikedStatusLog = mutableListOf<Pair<String, Boolean>>()
    var setDislikeStatusHandler: (suspend (String, Boolean) -> Unit)? = null
    val artistSubscriptionLog = mutableListOf<Pair<String, Boolean>>()
    var setArtistSubscriptionHandler: (suspend (String, Boolean) -> Unit)? = null

    override suspend fun setLikeStatus(videoId: String, liked: Boolean) {
        likedStatusLog.add(videoId to liked)
    }

    override suspend fun setDislikeStatus(videoId: String, disliked: Boolean) {
        dislikedStatusLog.add(videoId to disliked)
        setDislikeStatusHandler?.invoke(videoId, disliked)
    }

    override suspend fun setArtistSubscription(channelId: String, subscribed: Boolean) {
        artistSubscriptionLog.add(channelId to subscribed)
        setArtistSubscriptionHandler?.invoke(channelId, subscribed)
    }

    override suspend fun reportPlayback(
        videoId: String,
        playlistId: String?,
        durationSecs: ULong?,
    ) {
        reportPlaybackLog.add(videoId)
    }

    val ytmPlaylistAddsLog = mutableListOf<Pair<String, List<String>>>()
    val ytmPlaylistCreatesLog = mutableListOf<Pair<String, List<String>>>()
    val deletedPlaylistsLog = mutableListOf<String>()
    val ytmAttributionLog = mutableListOf<AndroidTrack>()

    override suspend fun addTracksToPlaylist(playlistId: String, videoIds: List<String>) {
        ytmPlaylistAddsLog.add(playlistId to videoIds)
    }

    override suspend fun removeTrackFromPlaylist(
        playlistId: String,
        videoId: String,
        setVideoId: String?,
    ) {
        // No-op in unit tests.
    }

    override suspend fun createPlaylist(
        title: String,
        description: String,
        videoIds: List<String>,
    ): String {
        ytmPlaylistCreatesLog.add(title to videoIds)
        return "PL_FAKE"
    }

    override suspend fun setPlaylistSaved(playlistId: String, saved: Boolean) {
        savedPlaylistsLog.add(playlistId to saved)
    }

    override suspend fun editPlaylistMetadata(
        playlistId: String,
        title: String?,
        description: String?,
        privacy: String?,
    ) = Unit

    override suspend fun deletePlaylist(playlistId: String) {
        deletedPlaylistsLog.add(playlistId)
    }

    override suspend fun uploadPlaylistCover(
        playlistId: String,
        imageBytes: ByteArray,
        mimeType: String,
    ) = Unit

    override suspend fun resolveStream(track: AndroidTrack): AndroidResolvedStream = try {
        resolveStreamHandler(track)
    } catch (ce: CancellationException) {
        cancelledResolveStreamCount.incrementAndGet()
        throw ce
    }

    override suspend fun resolveRecovery(track: AndroidTrack): AndroidResolvedStream = try {
        resolveRecoveryHandler(track)
    } catch (ce: CancellationException) {
        cancelledRecoveryCount.incrementAndGet()
        throw ce
    }

    override suspend fun resolveLosslessDownload(track: AndroidTrack, allowOpus: Boolean): AndroidResolvedStream? =
        resolveLosslessDownloadHandler(track, allowOpus)

    override suspend fun resolveHifiUpgrade(
        track: AndroidTrack,
        current: AndroidResolvedStream,
    ): AndroidResolvedStream? = try {
        resolveHifiUpgradeHandler(track, current)
    } catch (ce: CancellationException) {
        cancelledUpgradeCount.incrementAndGet()
        throw ce
    }

    override suspend fun fetchLyrics(track: AndroidTrack): List<AndroidLyricLine> = try {
        lyricsHandler(track)
    } catch (ce: CancellationException) {
        cancelledLyricsCount.incrementAndGet()
        throw ce
    }

    override suspend fun fetchAllLyrics(track: AndroidTrack): List<AndroidLyricsProviderResult> = try {
        allLyricsHandler?.invoke(track) ?: emptyList()
    } catch (ce: CancellationException) {
        cancelledLyricsCount.incrementAndGet()
        throw ce
    }

    override suspend fun fetchServerLyrics(track: AndroidTrack): List<AndroidLyricLine> = emptyList()

    override suspend fun clearLyricsCache() = Unit

    override suspend fun checkForUpdates(): AndroidUpdateInfo = checkForUpdatesForVersion("1.0.7")

    override suspend fun checkForUpdatesForVersion(currentVersion: String): AndroidUpdateInfo =
        AndroidUpdateInfo(
            currentVersion = currentVersion,
            latestVersion = currentVersion,
            updateAvailable = false,
            releaseUrl = "",
            apkDownloadUrl = null,
            releaseNotes = "",
        )

    override suspend fun searchJiosaavn(query: String, limit: UInt): List<AndroidTrack> = try {
        jioSaavnSearchHandler(query, limit)
    } catch (ce: CancellationException) {
        cancelledJioSaavnCount.incrementAndGet()
        throw ce
    }

    override suspend fun resolveJiosaavnById(rawId: String): AndroidJioSaavnStream? = try {
        jioSaavnByIdHandler(rawId)
    } catch (ce: CancellationException) {
        cancelledJioSaavnCount.incrementAndGet()
        throw ce
    }

    override suspend fun findJiosaavnUpgrade(
        track: AndroidTrack,
        currentBitrateKbps: UInt,
    ): AndroidJioSaavnStream? = try {
        jioSaavnUpgradeHandler(track, currentBitrateKbps)
    } catch (ce: CancellationException) {
        cancelledJioSaavnCount.incrementAndGet()
        throw ce
    }

    override suspend fun resolveMotionMedia(
        track: AndroidTrack,
        storefront: String?,
        countryCode: String?,
    ): AndroidMotionMedia? = try {
        motionMediaHandler(track, storefront, countryCode)
    } catch (ce: CancellationException) {
        cancelledMotionCount.incrementAndGet()
        throw ce
    }

    var musicVideoCandidateHandler: suspend (AndroidTrack) -> AndroidMusicVideoCandidate? = { null }
    var musicVideoStreamsHandler: suspend (String) -> AndroidResolvedMusicVideo = { videoId ->
        AndroidResolvedMusicVideo(
            videoId = videoId,
            qualities = emptyList(),
            audioUrl = null,
            audioBadge = "AAC",
            headers = emptyList(),
        )
    }

    override suspend fun resolveMusicVideoCandidate(
        track: AndroidTrack,
    ): AndroidMusicVideoCandidate? {
        musicVideoProbeLog.add(track.id)
        return musicVideoCandidateHandler(track)
    }

    override suspend fun resolveMusicVideoStreams(
        videoId: String,
    ): AndroidResolvedMusicVideo = musicVideoStreamsHandler(videoId)

    val fakeServers = mutableListOf<AndroidServerProfile>()
    var testServerConnectionHandler: suspend (AndroidServerProfile) -> String = { profile ->
        "${profile.kind.name} OK"
    }
    var serverLibrariesHandler: suspend (String) -> List<AndroidServerLibrary> = { emptyList() }
    var serverArtistsHandler: suspend (String, String?) -> List<AndroidHomeCard> = { _, _ -> emptyList() }
    var serverAlbumsHandler: suspend (String, String?, String?) -> List<AndroidHomeCard> = { _, _, _ -> emptyList() }
    var serverAlbumHandler: suspend (String) -> AndroidServerAlbum = { albumId ->
        AndroidServerAlbum(
            id = albumId,
            title = "Server Album",
            subtitle = "Server Artist",
            year = null,
            coverUrl = null,
            tracks = emptyList(),
        )
    }
    var serverPlaylistsHandler: suspend (String) -> List<AndroidPlaylist> = { emptyList() }
    var serverPlaylistTracksHandler: suspend (String) -> List<AndroidTrack> = { emptyList() }
    var webdavBrowseHandler: suspend (String, String?) -> AndroidWebDavListing = { _, _ ->
        AndroidWebDavListing(folders = emptyList(), tracks = emptyList())
    }
    var serverSearchHandler: suspend (String, String, UInt) -> AndroidServerSearchResult = { _, _, _ ->
        AndroidServerSearchResult(
            tracks = emptyList(),
            albums = emptyList(),
            artists = emptyList(),
            playlists = emptyList(),
        )
    }
    var allServersSearchHandler: suspend (String, UInt) -> AndroidServerSearchResult = { _, _ ->
        AndroidServerSearchResult(
            tracks = emptyList(),
            albums = emptyList(),
            artists = emptyList(),
            playlists = emptyList(),
        )
    }

    override suspend fun listServers(): List<AndroidServerProfile> = fakeServers.toList()

    override suspend fun upsertServer(profile: AndroidServerProfile): List<AndroidServerProfile> {
        val assigned = if (profile.id.isBlank()) {
            val prefix = when (profile.kind) {
                AndroidServerKind.JELLYFIN -> "jf"
                AndroidServerKind.SUBSONIC -> "sub"
                AndroidServerKind.WEB_DAV -> "dav"
                AndroidServerKind.SMB -> "smb"
            }
            profile.copy(id = "$prefix-${fakeServers.size + 1}")
        } else {
            profile
        }
        val idx = fakeServers.indexOfFirst { it.id == assigned.id }
        if (idx >= 0) {
            fakeServers[idx] = assigned
        } else {
            fakeServers.add(assigned)
        }
        return fakeServers.toList()
    }

    override suspend fun deleteServer(serverId: String): List<AndroidServerProfile> {
        fakeServers.removeAll { it.id == serverId }
        return fakeServers.toList()
    }

    override suspend fun setServerEnabled(
        serverId: String,
        enabled: Boolean,
    ): List<AndroidServerProfile> {
        val idx = fakeServers.indexOfFirst { it.id == serverId }
        if (idx >= 0) {
            fakeServers[idx] = fakeServers[idx].copy(enabled = enabled)
        }
        return fakeServers.toList()
    }

    override suspend fun testServerConnection(profile: AndroidServerProfile): String =
        testServerConnectionHandler(profile)

    override suspend fun listServerLibraries(serverId: String): List<AndroidServerLibrary> =
        serverLibrariesHandler(serverId)

    override suspend fun listServerArtists(
        serverId: String,
        libraryId: String?,
    ): List<AndroidHomeCard> = serverArtistsHandler(serverId, libraryId)

    override suspend fun listServerAlbums(
        serverId: String,
        libraryId: String?,
        artistId: String?,
    ): List<AndroidHomeCard> = serverAlbumsHandler(serverId, libraryId, artistId)

    override suspend fun getServerAlbum(albumId: String): AndroidServerAlbum =
        serverAlbumHandler(albumId)

    override suspend fun listServerPlaylists(serverId: String): List<AndroidPlaylist> =
        serverPlaylistsHandler(serverId)

    override suspend fun getServerPlaylistTracks(playlistId: String): List<AndroidTrack> =
        serverPlaylistTracksHandler(playlistId)

    override suspend fun browseWebdavFolder(
        serverId: String,
        folderPath: String?,
    ): AndroidWebDavListing = webdavBrowseHandler(serverId, folderPath)

    override suspend fun searchServer(
        serverId: String,
        query: String,
        limit: UInt,
    ): AndroidServerSearchResult = serverSearchHandler(serverId, query, limit)

    override suspend fun searchAllServers(
        query: String,
        limitPerServer: UInt,
    ): AndroidServerSearchResult = allServersSearchHandler(query, limitPerServer)

    var serverHealthHandler: suspend (String) -> AndroidServerHealthReport = { serverId ->
        val exists = fakeServers.any { it.id == serverId }
        AndroidServerHealthReport(
            alive = exists,
            latencyMs = if (exists) 12uL else null,
            message = if (exists) "OK" else "Not found",
        )
    }

    var serverSpeedTestHandler: suspend (String) -> AndroidServerSpeedTestReport = { serverId ->
        val exists = fakeServers.any { it.id == serverId }
        AndroidServerSpeedTestReport(
            alive = exists,
            latencyMs = if (exists) 14uL else 0uL,
            downloadMbps = if (exists) 184.5 else null,
            bytesTested = if (exists) 1_048_576uL else 0uL,
            sampleNote = if (exists) "Downloaded 1048576 bytes in 45ms" else "Not found",
        )
    }

    val fakePersonalPlaylists = mutableListOf<AndroidPersonalPlaylist>()
    private var nextPersonalPlaylistSeq = 1
    var attributePersonalTrackHandler: suspend (AndroidTrack) -> String? = { track ->
        if (signedIn) "ytm_${track.id}" else null
    }

    override suspend fun probeServerHealth(serverId: String): AndroidServerHealthReport =
        serverHealthHandler(serverId)

    override suspend fun runServerSpeedTest(serverId: String): AndroidServerSpeedTestReport =
        serverSpeedTestHandler(serverId)

    override suspend fun listPersonalPlaylists(): List<AndroidPersonalPlaylist> =
        fakePersonalPlaylists.toList()

    override suspend fun createPersonalPlaylist(name: String): AndroidPersonalPlaylist {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "Personal playlist name cannot be empty" }
        val now = (System.currentTimeMillis() / 1000L).toULong()
        val created = AndroidPersonalPlaylist(
            id = "personal:fake_${nextPersonalPlaylistSeq++}",
            name = clean,
            tracks = emptyList(),
            createdAtEpochSecs = now,
            updatedAtEpochSecs = now,
        )
        fakePersonalPlaylists.add(created)
        return created
    }

    override suspend fun renamePersonalPlaylist(
        playlistId: String,
        newName: String,
    ): AndroidPersonalPlaylist {
        val clean = newName.trim()
        require(clean.isNotEmpty()) { "Personal playlist name cannot be empty" }
        val idx = fakePersonalPlaylists.indexOfFirst { it.id == playlistId }
        require(idx >= 0) { "Personal playlist $playlistId not found" }
        val updated = fakePersonalPlaylists[idx].copy(
            name = clean,
            updatedAtEpochSecs = (System.currentTimeMillis() / 1000L).toULong(),
        )
        fakePersonalPlaylists[idx] = updated
        return updated
    }

    override suspend fun deletePersonalPlaylist(playlistId: String): Boolean =
        fakePersonalPlaylists.removeAll { it.id == playlistId }

    override suspend fun addTrackToPersonalPlaylist(
        playlistId: String,
        track: AndroidTrack,
    ): AndroidPersonalPlaylist {
        val idx = fakePersonalPlaylists.indexOfFirst { it.id == playlistId }
        require(idx >= 0) { "Personal playlist $playlistId not found" }
        val current = fakePersonalPlaylists[idx]
        val nextTracks = if (current.tracks.any { it.id == track.id }) {
            current.tracks
        } else {
            current.tracks + track
        }
        val updated = current.copy(
            tracks = nextTracks,
            updatedAtEpochSecs = (System.currentTimeMillis() / 1000L).toULong(),
        )
        fakePersonalPlaylists[idx] = updated
        return updated
    }

    override suspend fun removeTrackFromPersonalPlaylist(
        playlistId: String,
        trackId: String,
    ): AndroidPersonalPlaylist {
        val idx = fakePersonalPlaylists.indexOfFirst { it.id == playlistId }
        require(idx >= 0) { "Personal playlist $playlistId not found" }
        val current = fakePersonalPlaylists[idx]
        val updated = current.copy(
            tracks = current.tracks.filterNot { it.id == trackId },
            updatedAtEpochSecs = (System.currentTimeMillis() / 1000L).toULong(),
        )
        fakePersonalPlaylists[idx] = updated
        return updated
    }

    override suspend fun reorderPersonalPlaylistTrack(
        playlistId: String,
        fromIndex: Int,
        toIndex: Int,
    ): AndroidPersonalPlaylist {
        val idx = fakePersonalPlaylists.indexOfFirst { it.id == playlistId }
        require(idx >= 0) { "Personal playlist $playlistId not found" }
        val current = fakePersonalPlaylists[idx]
        require(fromIndex in current.tracks.indices) {
            "fromIndex $fromIndex out of bounds for playlist $playlistId (${current.tracks.size} tracks)"
        }
        require(toIndex in current.tracks.indices) {
            "toIndex $toIndex out of bounds for playlist $playlistId (${current.tracks.size} tracks)"
        }
        if (fromIndex == toIndex) return current
        val reordered = current.tracks.toMutableList()
        val moved = reordered.removeAt(fromIndex)
        reordered.add(toIndex, moved)
        val updated = current.copy(
            tracks = reordered,
            updatedAtEpochSecs = (System.currentTimeMillis() / 1000L).toULong(),
        )
        fakePersonalPlaylists[idx] = updated
        return updated
    }

    var exportPlaylistM3u8Handler: (suspend (String, List<AndroidTrack>) -> String)? = null
    var exportPlaylistJsonHandler: (suspend (String, List<AndroidTrack>) -> String)? = null
    var importPersonalPlaylistHandler: (suspend (String, String) -> AndroidPersonalPlaylist)? = null
    var deduplicatePersonalPlaylistHandler: (suspend (String) -> AndroidDeduplicateResult)? = null

    override suspend fun exportPlaylistM3u8(
        name: String,
        tracks: List<AndroidTrack>,
    ): String = try {
        exportPlaylistM3u8Handler?.invoke(name, tracks) ?: buildString {
            val safeName = name.replace("\r", " ").replace("\n", " ").trim().ifEmpty { "Playlist" }
            appendLine("#EXTM3U")
            appendLine("#PLAYLIST:$safeName")
            tracks.forEach { t ->
                val dur = t.durationSecs?.toLong() ?: -1L
                val artist = t.artist.replace("\r", " ").replace("\n", " ").trim()
                val title = t.title.replace("\r", " ").replace("\n", " ").trim()
                appendLine("#EXTINF:$dur,$artist - $title")
                appendLine("#EXT-SONATA-ID:${t.id}")
                if (t.album.isNotBlank()) {
                    appendLine("#EXT-SONATA-ALBUM:${t.album.replace("\r", " ").replace("\n", " ").trim()}")
                }
                val uri = if (t.id.startsWith("local:") || t.id.startsWith("jellyfin:") ||
                    t.id.startsWith("subsonic:") || t.id.startsWith("smb:") ||
                    t.id.startsWith("webdav:") || t.id.startsWith("spotify:")
                ) {
                    t.id
                } else {
                    "https://music.youtube.com/watch?v=${t.id}"
                }
                appendLine(uri)
            }
        }
    } catch (ce: CancellationException) {
        cancelledPlaylistIoCount.incrementAndGet()
        throw ce
    }

    override suspend fun exportPlaylistJson(
        name: String,
        tracks: List<AndroidTrack>,
    ): String = try {
        exportPlaylistJsonHandler?.invoke(name, tracks) ?: JSONObject().apply {
            put("version", 1)
            put("name", name.trim().ifEmpty { "Playlist" })
            put("exported_at_epoch_secs", System.currentTimeMillis() / 1000L)
            put(
                "tracks",
                JSONArray().apply {
                    tracks.forEach { t ->
                        put(
                            JSONObject().apply {
                                put("id", t.id)
                                put("title", t.title)
                                put("artist", t.artist)
                                put("album", t.album)
                                t.durationSecs?.let { dur -> put("duration_secs", dur.toLong()) }
                            },
                        )
                    }
                },
            )
        }.toString(2)
    } catch (ce: CancellationException) {
        cancelledPlaylistIoCount.incrementAndGet()
        throw ce
    }

    override suspend fun importPersonalPlaylist(
        content: String,
        fallbackName: String,
    ): AndroidPersonalPlaylist = try {
        importPersonalPlaylistHandler?.invoke(content, fallbackName) ?: run {
            if (content.toByteArray(Charsets.UTF_8).size > MAX_PLAYLIST_IMPORT_BYTES) {
                throw PlaylistImportTooLargeException()
            }
            val trimmed = content.trim()
            require(trimmed.isNotEmpty()) { "Playlist content is empty" }
            var resolvedName = fallbackName.trim().ifEmpty { "Imported Playlist" }
            val parsedTracks = mutableListOf<AndroidTrack>()
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                val arr = if (trimmed.startsWith("{")) {
                    val obj = JSONObject(trimmed)
                    obj.optString("name").trim().takeIf { it.isNotEmpty() }?.let { resolvedName = it }
                    obj.getJSONArray("tracks")
                } else {
                    JSONArray(trimmed)
                }
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    parsedTracks.add(
                        AndroidTrack(
                            id = item.getString("id"),
                            title = item.optString("title", "Unknown"),
                            artist = item.optString("artist", ""),
                            album = item.optString("album", ""),
                            durationSecs = if (item.has("duration_secs")) item.optLong("duration_secs").toULong() else null,
                            thumbnailUrl = null,
                            liked = false,
                        ),
                    )
                }
            } else {
                var pendingTitle = ""
                var pendingArtist = ""
                var pendingAlbum = ""
                var pendingId = ""
                var pendingDur: ULong? = null
                trimmed.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                    when {
                        line.startsWith("#PLAYLIST:") -> {
                            line.removePrefix("#PLAYLIST:").trim().takeIf { it.isNotEmpty() }?.let { resolvedName = it }
                        }
                        line.startsWith("#EXTINF:") -> {
                            val meta = line.removePrefix("#EXTINF:")
                            val dur = meta.substringBefore(',').trim().toLongOrNull()
                            pendingDur = if (dur != null && dur > 0L) dur.toULong() else null
                            val display = meta.substringAfter(',', "").trim()
                            if (" - " in display) {
                                pendingArtist = display.substringBefore(" - ").trim()
                                pendingTitle = display.substringAfter(" - ").trim()
                            } else {
                                pendingTitle = display
                            }
                        }
                        line.startsWith("#EXT-SONATA-ID:") -> {
                            pendingId = line.removePrefix("#EXT-SONATA-ID:").trim()
                        }
                        line.startsWith("#EXT-SONATA-ALBUM:") -> {
                            pendingAlbum = line.removePrefix("#EXT-SONATA-ALBUM:").trim()
                        }
                        !line.startsWith("#") -> {
                            val trackId = pendingId.ifBlank {
                                if ("watch?v=" in line) line.substringAfter("watch?v=").substringBefore('&') else line
                            }
                            parsedTracks.add(
                                AndroidTrack(
                                    id = trackId,
                                    title = pendingTitle.ifBlank { trackId },
                                    artist = pendingArtist,
                                    album = pendingAlbum,
                                    durationSecs = pendingDur,
                                    thumbnailUrl = null,
                                    liked = false,
                                ),
                            )
                            pendingTitle = ""
                            pendingArtist = ""
                            pendingAlbum = ""
                            pendingId = ""
                            pendingDur = null
                        }
                    }
                }
            }
            require(parsedTracks.isNotEmpty()) { "No tracks found in playlist" }
            val now = (System.currentTimeMillis() / 1000L).toULong()
            val created = AndroidPersonalPlaylist(
                id = "personal:fake_${nextPersonalPlaylistSeq++}",
                name = resolvedName,
                tracks = parsedTracks,
                createdAtEpochSecs = now,
                updatedAtEpochSecs = now,
            )
            fakePersonalPlaylists.add(created)
            created
        }
    } catch (ce: CancellationException) {
        cancelledPlaylistIoCount.incrementAndGet()
        throw ce
    }

    override suspend fun deduplicatePersonalPlaylist(
        playlistId: String,
    ): AndroidDeduplicateResult = try {
        deduplicatePersonalPlaylistHandler?.invoke(playlistId) ?: run {
            val idx = fakePersonalPlaylists.indexOfFirst { it.id == playlistId }
            require(idx >= 0) { "Personal playlist $playlistId not found" }
            val current = fakePersonalPlaylists[idx]
            val seenIds = HashSet<String>()
            val seenKeys = HashSet<String>()
            val deduped = ArrayList<AndroidTrack>(current.tracks.size)
            for (t in current.tracks) {
                val normId = if (t.id.startsWith("local:", ignoreCase = true)) {
                    t.id.trim().lowercase()
                } else {
                    t.id.trim()
                }
                val normTitle = t.title
                    .replace(Regex("\\s*\\((?:Official\\s+(?:Audio|Video)|Lyric\\s+Video)\\)\\s*", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .lowercase()
                val normArtist = t.artist.replace(Regex("\\s+"), " ").trim().lowercase()
                val key = if (normTitle.isNotEmpty() && normArtist.isNotEmpty()) "$normTitle|$normArtist" else ""
                if ((normId.isNotEmpty() && !seenIds.add(normId)) || (key.isNotEmpty() && !seenKeys.add(key))) {
                    continue
                }
                deduped.add(t)
            }
            val removed = current.tracks.size - deduped.size
            val updated = current.copy(
                tracks = deduped,
                updatedAtEpochSecs = (System.currentTimeMillis() / 1000L).toULong(),
            )
            fakePersonalPlaylists[idx] = updated
            AndroidDeduplicateResult(playlist = updated, removedCount = removed.toUInt())
        }
    } catch (ce: CancellationException) {
        cancelledPlaylistIoCount.incrementAndGet()
        throw ce
    }

    override suspend fun attributePersonalTrackToYtm(track: AndroidTrack): String? {
        ytmAttributionLog.add(track)
        return attributePersonalTrackHandler(track)
    }

    var fakeScrobbleConfig = AndroidScrobbleConfig(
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
    )
    val nowPlayingScrobblesLog = mutableListOf<AndroidTrack>()
    val submittedScrobblesLog = mutableListOf<Pair<AndroidTrack, ULong?>>()

    data class FakeStatEvent(
        val track: AndroidTrack,
        val sourceTag: String,
        val playedSecs: ULong,
        val playedAtUnix: ULong,
    )

    val recordedStatsLog = mutableListOf<FakeStatEvent>()
    var fakeStatsNowUnix: ULong = 1_700_500_000uL

    override suspend fun getScrobbleConfig(): AndroidScrobbleConfig = fakeScrobbleConfig

    override suspend fun saveScrobbleConfig(config: AndroidScrobbleConfig): AndroidScrobbleConfig {
        fakeScrobbleConfig = config
        return config
    }

    override suspend fun scrobbleNowPlaying(track: AndroidTrack) {
        nowPlayingScrobblesLog.add(track)
    }

    override suspend fun scrobbleSubmit(track: AndroidTrack, timestampUnix: ULong?) {
        submittedScrobblesLog.add(track to timestampUnix)
    }

    override suspend fun recordListeningStat(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        playedAtUnix: ULong?,
    ) {
        val resolvedTag = sourceTag.trim().ifEmpty {
            when {
                track.id.startsWith("local:") -> "LOC"
                track.id.startsWith("jellyfin:") -> "JFN"
                track.id.startsWith("subsonic:") -> "SUB"
                track.id.startsWith("smb:") -> "SMB"
                track.id.startsWith("webdav:") -> "DAV"
                track.id.startsWith("jiosaavn:") -> "JIO"
                else -> "YTM"
            }
        }
        recordedStatsLog.add(
            FakeStatEvent(
                track = track,
                sourceTag = resolvedTag,
                playedSecs = playedSecs,
                playedAtUnix = playedAtUnix ?: fakeStatsNowUnix,
            ),
        )
    }

    var replayGainTagsHandler: suspend (String) -> ReplayGainMetadata? = { null }

    override suspend fun readReplayGainTags(filePath: String): ReplayGainMetadata? =
        replayGainTagsHandler(filePath)

    override suspend fun queryListeningStats(window: AndroidStatsWindow): AndroidStatsSummary {
        val now = fakeStatsNowUnix
        val cutoff = when (window) {
            AndroidStatsWindow.WEEK -> if (now > 7uL * 86_400uL) now - 7uL * 86_400uL else 0uL
            AndroidStatsWindow.MONTH -> if (now > 30uL * 86_400uL) now - 30uL * 86_400uL else 0uL
            AndroidStatsWindow.YEAR -> if (now > 365uL * 86_400uL) now - 365uL * 86_400uL else 0uL
            AndroidStatsWindow.ALL_TIME -> 0uL
        }
        val filtered = recordedStatsLog.filter { it.playedAtUnix >= cutoff && it.playedAtUnix <= now }
        val totalPlayedSecs = filtered.sumOf { it.playedSecs }
        val topArtists = filtered
            .filter { it.track.artist.isNotBlank() }
            .groupBy { it.track.artist }
            .map { (artist, events) ->
                AndroidArtistStat(
                    artist = artist,
                    plays = events.size.toULong(),
                    minutes = events.sumOf { it.playedSecs } / 60uL,
                )
            }
            .sortedByDescending { it.plays }
        val topTracks = filtered
            .filter { it.track.title.isNotBlank() }
            .groupBy { Triple(it.track.id, it.track.title, it.track.artist) }
            .map { (_, events) ->
                val sample = events.first()
                AndroidTrackStat(
                    trackId = sample.track.id,
                    title = sample.track.title,
                    artist = sample.track.artist,
                    album = sample.track.album,
                    sourceTag = sample.sourceTag,
                    plays = events.size.toULong(),
                    minutes = events.sumOf { it.playedSecs } / 60uL,
                )
            }
            .sortedByDescending { it.plays }
        val topAlbums = filtered
            .filter { it.track.album.isNotBlank() }
            .groupBy { it.track.album to it.track.artist }
            .map { (key, events) ->
                AndroidAlbumStat(
                    album = key.first,
                    artist = key.second,
                    plays = events.size.toULong(),
                    minutes = events.sumOf { it.playedSecs } / 60uL,
                )
            }
            .sortedByDescending { it.plays }
        val sourceBreakdown = filtered
            .groupBy { it.sourceTag }
            .map { (tag, events) ->
                AndroidSourceStat(
                    sourceTag = tag,
                    plays = events.size.toULong(),
                    minutes = events.sumOf { it.playedSecs } / 60uL,
                )
            }
            .sortedByDescending { it.plays }
        return AndroidStatsSummary(
            totalPlays = filtered.size.toULong(),
            totalMinutes = totalPlayedSecs / 60uL,
            uniqueTracks = filtered.mapNotNull { it.track.id.takeIf(String::isNotBlank) }.toSet().size.toULong(),
            uniqueArtists = filtered.mapNotNull { it.track.artist.takeIf(String::isNotBlank) }.toSet().size.toULong(),
            streakDays = if (filtered.isEmpty()) 0uL else 1uL,
            topArtists = topArtists,
            topTracks = topTracks,
            topAlbums = topAlbums,
            sourceBreakdown = sourceBreakdown,
        )
    }

    var fakeAutomixStatus = AndroidAutomixModelsStatus(
        ready = false,
        downloading = false,
        modelsDir = "",
        totalBytes = 0uL,
        presentFiles = emptyList(),
        lastError = null,
    )
    val fakeTrackAnalyses = linkedMapOf<String, AndroidTrackAnalysis>()
    var automixStatusHandler: suspend () -> AndroidAutomixModelsStatus = { fakeAutomixStatus }
    var automixDownloadHandler: suspend () -> AndroidAutomixModelsStatus = { fakeAutomixStatus }
    var automixDeleteHandler: suspend () -> AndroidAutomixModelsStatus = {
        fakeAutomixStatus = fakeAutomixStatus.copy(
            ready = false,
            downloading = false,
            totalBytes = 0uL,
            presentFiles = emptyList(),
            lastError = null,
        )
        fakeAutomixStatus
    }
    var getCachedTrackAnalysisHandler: suspend (String) -> AndroidTrackAnalysis? = { id ->
        fakeTrackAnalyses[id]
    }
    var saveTrackAnalysisHandler: suspend (AndroidTrackAnalysis) -> Unit = { analysis ->
        fakeTrackAnalyses[analysis.trackId] = analysis
    }
    var computeBeatThisMelHandler: suspend (ByteArray) -> AndroidBeatThisMel = { pcm ->
        val frames = if (pcm.isEmpty()) 0u else 10u
        AndroidBeatThisMel(
            frames = frames,
            nMels = 128u,
            data = ByteArray(frames.toInt() * 128 * 4),
        )
    }
    var decodeBeatThisActivationsHandler: suspend (List<Float>, List<Float>) -> AndroidDecodedBeats = { _, _ ->
        AndroidDecodedBeats(
            bpm = 120.0,
            beatsSecs = (0..16).map { it * 0.5 },
            downbeatsSecs = (0..4).map { it * 2.0 },
        )
    }
    var computeUmxhqStftMagHandler: suspend (ByteArray) -> AndroidUmxhqStft = { pcm ->
        val frames = if (pcm.isEmpty()) 0u else 10u
        AndroidUmxhqStft(
            frames = frames,
            channels = 2u,
            freqBins = 2049u,
            data = ByteArray(frames.toInt() * 2 * 2049 * 4),
        )
    }
    var computeVocalActivityEnvelopeHandler: suspend (ByteArray, ByteArray, UInt, UInt, UInt, Double) -> List<Float> =
        { _, _, frames, _, _, _ -> List(frames.toInt().coerceAtLeast(1)) { 0.1f } }
    var computeIntroOutroAndRmsHandler: suspend (ByteArray, List<Float>, Double) -> AndroidIntroOutroAndRms =
        { _, _, dur ->
            AndroidIntroOutroAndRms(
                introEndSecs = if (dur >= 8.0) 4.0 else null,
                outroStartSecs = if (dur >= 16.0) dur - 8.0 else null,
                loudnessRmsDb = -12.0,
            )
        }
    var planAutomixTransitionHandler: suspend (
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
    ) -> AndroidTransitionPlan = { automixEnabled, crossfadeSecs, videoMode, audioExclusive, repeatMode, _, _, _, currentTrack, nextTrack, outDur, _, outAna, inAna ->
        val overlap = crossfadeSecs.toDouble().coerceAtMost(outDur).coerceAtLeast(0.0)
        when {
            crossfadeSecs.toInt() <= 0 || videoMode || audioExclusive || repeatMode.toInt() == 1 || currentTrack == null || nextTrack == null ->
                AndroidTransitionPlan(
                    kind = "bypass",
                    outCueSecs = outDur,
                    inCueSecs = 0.0,
                    overlapSecs = 0.0,
                    tempoRatio = 1.0,
                    tempoRampStartRatio = 1.0,
                    vocalClashAvoided = false,
                    outBpm = outAna?.bpm,
                    inBpm = inAna?.bpm,
                    loopMixBars = null,
                    loopStartSecs = null,
                    loopEndSecs = null,
                    reason = "bypass_policy",
                )
            !automixEnabled || outAna == null || inAna == null || outAna.bpm == null || inAna.bpm == null ->
                AndroidTransitionPlan(
                    kind = "plain_crossfade_fallback",
                    outCueSecs = (outDur - overlap).coerceAtLeast(0.0),
                    inCueSecs = 0.0,
                    overlapSecs = overlap,
                    tempoRatio = 1.0,
                    tempoRampStartRatio = 1.0,
                    vocalClashAvoided = false,
                    outBpm = outAna?.bpm,
                    inBpm = inAna?.bpm,
                    loopMixBars = null,
                    loopStartSecs = null,
                    loopEndSecs = null,
                    reason = if (!automixEnabled) "automix_disabled" else "missing_track_analysis",
                )
            else ->
                AndroidTransitionPlan(
                    kind = "beat_aligned_crossfade",
                    outCueSecs = (outDur - 8.0).coerceAtLeast(0.0),
                    inCueSecs = 0.0,
                    overlapSecs = 8.0,
                    tempoRatio = 1.0,
                    tempoRampStartRatio = 1.0,
                    vocalClashAvoided = true,
                    outBpm = outAna.bpm,
                    inBpm = inAna.bpm,
                    loopMixBars = null,
                    loopStartSecs = null,
                    loopEndSecs = null,
                    reason = "beat_aligned_vocal_clear",
                )
        }
    }

    override suspend fun automixModelsStatus(): AndroidAutomixModelsStatus = automixStatusHandler()

    override suspend fun downloadAutomixModels(): AndroidAutomixModelsStatus = automixDownloadHandler()

    override suspend fun deleteAutomixModels(): AndroidAutomixModelsStatus = automixDeleteHandler()

    override suspend fun getCachedTrackAnalysis(trackId: String): AndroidTrackAnalysis? =
        getCachedTrackAnalysisHandler(trackId)

    override suspend fun saveTrackAnalysis(analysis: AndroidTrackAnalysis) =
        saveTrackAnalysisHandler(analysis)

    override suspend fun computeBeatThisMel(monoPcm22050Le: ByteArray): AndroidBeatThisMel =
        computeBeatThisMelHandler(monoPcm22050Le)

    override suspend fun decodeBeatThisActivations(
        beatLogits: List<Float>,
        downbeatLogits: List<Float>,
    ): AndroidDecodedBeats = decodeBeatThisActivationsHandler(beatLogits, downbeatLogits)

    override suspend fun computeUmxhqStftMag(stereoPcm44100Le: ByteArray): AndroidUmxhqStft =
        computeUmxhqStftMagHandler(stereoPcm44100Le)

    override suspend fun computeVocalActivityEnvelope(
        mixMagLe: ByteArray,
        vocalsMagLe: ByteArray,
        frames: UInt,
        channels: UInt,
        freqBins: UInt,
        hopSecs: Double,
    ): List<Float> = computeVocalActivityEnvelopeHandler(
        mixMagLe,
        vocalsMagLe,
        frames,
        channels,
        freqBins,
        hopSecs,
    )

    override suspend fun computeIntroOutroAndRms(
        monoPcm22050Le: ByteArray,
        vocalActivity: List<Float>,
        durationSecs: Double,
    ): AndroidIntroOutroAndRms = computeIntroOutroAndRmsHandler(
        monoPcm22050Le,
        vocalActivity,
        durationSecs,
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
    ): AndroidTransitionPlan = planAutomixTransitionHandler(
        automixEnabled,
        configuredCrossfadeSecs,
        videoMode,
        audioExclusive,
        repeatMode,
        shuffle,
        currentIndex,
        nextIndex,
        currentTrack,
        nextTrack,
        outgoingDurationSecs,
        incomingDurationSecs,
        outgoingAnalysis,
        incomingAnalysis,
    )
}
