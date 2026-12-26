package dev.sonata.android.data

import kotlinx.coroutines.CancellationException
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidActiveProviderState
import uniffi.sonata_android.AndroidAlbumStat
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidArtistStat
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
import uniffi.sonata_android.AndroidLyricsProviderResult
import uniffi.sonata_android.AndroidMoodCategory
import uniffi.sonata_android.AndroidMoodChip
import uniffi.sonata_android.AndroidMotionMedia
import uniffi.sonata_android.AndroidMusicVideoCandidate
import uniffi.sonata_android.AndroidPendingExtensionVerification
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidProviderAccountStatus
import uniffi.sonata_android.AndroidProviderCapabilities
import uniffi.sonata_android.AndroidReplayGain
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
import uniffi.sonata_android.AndroidSourceStat
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTidalDeviceAuthPollOutcome
import uniffi.sonata_android.AndroidTidalDeviceAuthSession
import uniffi.sonata_android.AndroidTidalPkceAuthStart
import uniffi.sonata_android.AndroidClapAnalysis
import uniffi.sonata_android.AndroidHfModelStatus
import uniffi.sonata_android.AndroidHfUpdateResult
import uniffi.sonata_android.AndroidModelAnalysisCounts
import uniffi.sonata_android.AndroidSonataMel
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidTrackAnalysis
import uniffi.sonata_android.AndroidTrackStat
import uniffi.sonata_android.AndroidTransitionPlan
import uniffi.sonata_android.AndroidUpdateInfo
import uniffi.sonata_android.AndroidTasteClusterSummary
import uniffi.sonata_android.AndroidWebDavListing
import uniffi.sonata_android.SonataAndroidEngine

/**
 * Decoded result of Rust `finishBeatThisAndVadAnalysis(...)`, decoupled from generated struct name
 * so Kotlin consumers stay stable across minor UniFFI schema adjustments.
 */
data class BeatThisVadAnalysisResult(
    val bpm: Double?,
    val beatsSecs: List<Double>,
    val downbeatsSecs: List<Double>,
    val vocalActivity: List<Float>,
    val introEndSecs: Double?,
    val outroStartSecs: Double?,
    val loudnessRmsDb: Double,
    val camelotKey: String?,
)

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
 * Minimal discovery candidate reference carrying real artist/title metadata so catalog
 * resolution searches human-readable queries instead of raw canonical candidate keys.
 */
data class PendingDiscoveryRef(
    val candidateKey: String,
    val title: String,
    val artist: String,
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
 * Catalog, provider authentication, cipher solver, and library/playlist mutation seam over
 * [SonataAndroidEngine].
 *
 * Only tiny memory-only operations ([isSignedIn], [getActiveProviderState],
 * [startTidalPkceAuth], [setJsCipherSolver]) remain synchronous; every network, resolver,
 * session, and disk/SQLite operation is a cancellable `suspend` call.
 */
interface CatalogAuthGateway {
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
    suspend fun searchCatalog(query: String): AndroidHomeShelf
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
}

/**
 * Stream resolution, ReplayGain tag reading, lyrics, JioSaavn, motion artwork, and music video seam.
 */
interface MediaStreamGateway {
    suspend fun resolveStream(track: AndroidTrack): AndroidResolvedStream
    suspend fun resolveRecovery(track: AndroidTrack): AndroidResolvedStream
    suspend fun resolveLosslessDownload(track: AndroidTrack, allowOpus: Boolean): AndroidResolvedStream?
    suspend fun resolveHifiUpgrade(
        track: AndroidTrack,
        current: AndroidResolvedStream,
    ): AndroidResolvedStream?
    suspend fun readReplayGainTags(filePath: String): ReplayGainMetadata?
    suspend fun readLocalTrackTags(filePath: String): uniffi.sonata_android.AndroidLocalTrackTags? = null
    suspend fun writeLocalTrackTags(
        filePath: String,
        tags: uniffi.sonata_android.AndroidLocalTrackTags,
        coverBytes: ByteArray?,
        removeCover: Boolean,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Not supported"))

    suspend fun fetchLyrics(track: AndroidTrack): List<AndroidLyricLine>
    suspend fun fetchAllLyrics(track: AndroidTrack): List<AndroidLyricsProviderResult> = emptyList()
    suspend fun fetchServerLyrics(track: AndroidTrack): List<AndroidLyricLine>
    suspend fun clearLyricsCache()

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
    suspend fun resolveFallbackArtworkUrl(track: AndroidTrack): String? = null
    suspend fun resolveMusicVideoCandidate(track: AndroidTrack): AndroidMusicVideoCandidate?
    suspend fun resolveMusicVideoStreams(videoId: String): AndroidResolvedMusicVideo
}

/**
 * Self-hosted music server (Jellyfin, Subsonic, WebDAV, SMB) management, browsing, search,
 * health probing, and speed testing seam.
 */
interface ServersGateway {
    suspend fun listServers(): List<AndroidServerProfile>
    suspend fun upsertServer(profile: AndroidServerProfile): List<AndroidServerProfile>
    suspend fun deleteServer(serverId: String): List<AndroidServerProfile>
    suspend fun setServerEnabled(serverId: String, enabled: Boolean): List<AndroidServerProfile>
    suspend fun testServerConnection(profile: AndroidServerProfile): String
    suspend fun listServerLibraries(serverId: String): List<AndroidServerLibrary>
    suspend fun listServerArtists(serverId: String, libraryId: String?): List<AndroidHomeCard>
    suspend fun listServerAlbums(
        serverId: String,
        libraryId: String?,
        artistId: String?,
    ): List<AndroidHomeCard>
    suspend fun getServerAlbum(albumId: String): AndroidServerAlbum
    suspend fun listServerPlaylists(serverId: String): List<AndroidPlaylist>
    suspend fun getServerPlaylistTracks(playlistId: String): List<AndroidTrack>
    suspend fun browseWebdavFolder(serverId: String, folderPath: String?): AndroidWebDavListing
    suspend fun searchServer(serverId: String, query: String, limit: UInt): AndroidServerSearchResult
    suspend fun searchAllServers(query: String, limitPerServer: UInt): AndroidServerSearchResult
    suspend fun probeServerHealth(serverId: String): AndroidServerHealthReport
    suspend fun runServerSpeedTest(serverId: String): AndroidServerSpeedTestReport
}

/**
 * Personal playlists (CRUD, import/export, deduplication, attribution), scrobbling,
 * on-device listening statistics, and app update check seam.
 */
interface PersonalStatsGateway {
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
    suspend fun verifyListenBrainz(token: String, username: String): AndroidScrobbleCheckResult =
        AndroidScrobbleCheckResult(ok = false, service = "listenbrainz", username = "", message = "Unavailable")
    suspend fun verifyLastFm(
        apiKey: String,
        apiSecret: String,
        sessionKey: String,
        username: String,
    ): AndroidScrobbleCheckResult =
        AndroidScrobbleCheckResult(ok = false, service = "lastfm", username = "", message = "Unavailable")
    suspend fun scrobbleNowPlaying(track: AndroidTrack)
    suspend fun scrobbleSubmit(track: AndroidTrack, timestampUnix: ULong?)

    suspend fun recordListeningStat(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        playedAtUnix: ULong?,
    )
    suspend fun queryListeningStats(window: AndroidStatsWindow): AndroidStatsSummary

    suspend fun recordPlayOutcome(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        localHour: UByte?,
        manualSelect: Boolean,
        playedAtUnix: ULong?,
    ) = recordListeningStat(track, sourceTag, playedSecs, playedAtUnix)

    suspend fun getPersonalMixes(
        candidates: List<AndroidTrack>,
        likedTrackIds: List<String>,
        dislikedTrackIds: List<String> = emptyList(),
        localHour: UByte?,
        forceRefresh: Boolean,
        scopeKey: String = "",
        clapEnabled: Boolean = true,
    ): List<uniffi.sonata_android.AndroidPersonalMix> = emptyList()

    suspend fun refreshPersonalMix(
        mixId: String,
        candidates: List<AndroidTrack>,
        likedTrackIds: List<String>,
        dislikedTrackIds: List<String> = emptyList(),
        localHour: UByte?,
        scopeKey: String = "",
        clapEnabled: Boolean = true,
    ): uniffi.sonata_android.AndroidPersonalMix? = null

    suspend fun syncTrackFeedback(
        trackId: String,
        title: String,
        artist: String,
        liked: Boolean,
        disliked: Boolean,
    ) = Unit

    suspend fun checkpointStatsDb() = Unit

    suspend fun excludeFromMixes(scope: String, key: String, displayLabel: String) = Unit
    suspend fun removeMixExclusion(scope: String, key: String) = Unit
    suspend fun listMixExclusions(): List<uniffi.sonata_android.AndroidMixExclusion> = emptyList()
    suspend fun isMixHistoryPaused(): Boolean = false
    suspend fun setMixHistoryPaused(paused: Boolean) = Unit
    suspend fun clearMixHistory() = Unit

    suspend fun checkForUpdates(): AndroidUpdateInfo
    suspend fun checkForUpdatesForVersion(currentVersion: String): AndroidUpdateInfo
}

private val DEDUP_TRAILING_SUFFIXES = listOf(
    "(official audio)",
    "(official video)",
    "(lyric video)",
    "(official lyric video)",
    "(official music video)",
    "[official audio]",
    "[official video]",
    "[lyric video]",
    "[official lyric video]",
    "[official music video]",
)

/**
 * Pure-Kotlin mirror of Rust `sonata_core::stats::canonical_track_key` for JVM unit tests
 * and fallback gateways where `libsonata_android.so` is not loaded.
 */
internal fun pureKotlinCanonicalTrackKey(title: String, artist: String): String {
    fun normalizeForDedup(raw: String): String {
        var current = raw.trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .lowercase(java.util.Locale.ROOT)
        while (true) {
            var stripped = false
            for (suffix in DEDUP_TRAILING_SUFFIXES) {
                if (current.endsWith(suffix)) {
                    current = current.removeSuffix(suffix).trim()
                    stripped = true
                    break
                }
            }
            if (!stripped) break
        }
        return current
    }

    val primaryArtist = artist
        .substringBefore(',')
        .substringBefore('&')
        .substringBefore(" feat.")
        .substringBefore(" ft.")
    val t = normalizeForDedup(title)
    val a = normalizeForDedup(primaryArtist)
    return if (t.isEmpty() && a.isEmpty()) "" else "$t|$a"
}

/**
 * Automix ONNX model lifecycle, track analysis cache, DSP kernels, and transition planner seam.
 */
interface AutomixGateway {
    fun canonicalTrackKey(title: String, artist: String): String =
        pureKotlinCanonicalTrackKey(title, artist)

    suspend fun syncLikedTracksBatch(tracks: List<AndroidTrack>): UInt = 0u

    suspend fun getTasteClusterSummary(scope: String = "global"): AndroidTasteClusterSummary? = null

    suspend fun updateTasteClusterFromEvent(
        trackId: String,
        outcome: String,
        playedSecs: ULong,
    ) = Unit

    suspend fun updateMixBanditReward(
        clusterId: Long,
        reward: Float,
    ) = Unit

    suspend fun getCachedTrackAnalysis(trackId: String): AndroidTrackAnalysis?
    suspend fun saveTrackAnalysis(analysis: AndroidTrackAnalysis)
    suspend fun saveTrackAnalysisWithKey(analysis: AndroidTrackAnalysis, canonicalKey: String) =
        saveTrackAnalysis(analysis)
    suspend fun computeSonataMel(monoPcm22050Le: ByteArray): AndroidSonataMel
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

    suspend fun getHfModelsStatus(verifyHashes: Boolean = false): List<AndroidHfModelStatus> =
        emptyList()

    suspend fun syncHfModels(force: Boolean = false): List<AndroidHfUpdateResult> = emptyList()

    suspend fun downloadOrUpdateHfModel(
        kind: String,
        force: Boolean = false,
    ): AndroidHfUpdateResult? = null

    suspend fun computeClapMelFeatures(
        pcmMono: List<Float>,
        sampleRate: UInt,
    ): AndroidSonataMel = AndroidSonataMel(frames = 0u, nMels = 64u, data = ByteArray(0))

    suspend fun saveClapEmbedding(
        trackId: String,
        canonicalKey: String,
        analysis: AndroidClapAnalysis,
    ) = Unit

    suspend fun getClapEmbedding(trackId: String): AndroidClapAnalysis? = null

    suspend fun finishBeatThisAndVadAnalysis(
        monoPcm22050Le: ByteArray,
        beatLogits: List<Float>,
        downbeatLogits: List<Float>,
        vadProbs: List<Float>,
        durationSecs: Double,
    ): BeatThisVadAnalysisResult = error("finishBeatThisAndVadAnalysis unavailable")

    suspend fun getModelAnalysisCounts(): AndroidModelAnalysisCounts =
        AndroidModelAnalysisCounts(
            analyzedTrackCount = 0uL,
            clapCount = 0uL,
            discoveryCandidateCount = 0uL,
        )

    suspend fun getDiscoverySeeds(): List<String> = emptyList()

    suspend fun syncDiscoveryCandidates(
        candidates: List<AndroidTrack>,
        source: String = "radio",
    ): UInt = 0u

    suspend fun listPendingDiscoveryItems(limit: UInt = 20u): List<PendingDiscoveryRef> = emptyList()

    suspend fun listPendingDiscoveryCandidates(limit: UInt = 20u): List<String> =
        listPendingDiscoveryItems(limit).map { it.candidateKey }

    suspend fun markDiscoveryCandidateResolved(
        candidateId: String,
        trackId: String?,
    ) = Unit

    suspend fun recordMixExposureEntries(
        mixId: String,
        entries: List<Pair<String, String>>,
    ) = Unit

    suspend fun recordMixExposure(
        mixId: String,
        trackIds: List<String>,
    ) = Unit
}

internal fun emptyExtensionsSnapshot(): AndroidExtensionsSnapshot = AndroidExtensionsSnapshot(
    registries = emptyList(),
    installed = emptyList(),
    streamPriority = emptyList(),
    lyricsPriority = emptyList(),
    metadataPriority = emptyList(),
    allowLocalNetwork = false,
)

internal fun emptyExtensionCatalog(): AndroidExtensionCatalog = AndroidExtensionCatalog(
    version = 1u,
    updatedAt = "",
    extensions = emptyList(),
)

internal fun emptyInstalledExtension(id: String = ""): AndroidInstalledExtension = AndroidInstalledExtension(
    id = id,
    displayName = id,
    version = "",
    description = "",
    author = "",
    homepage = "",
    registryUrl = null,
    registryEntryId = null,
    sha256 = "",
    installedAt = "",
    enabled = false,
    types = emptyList(),
    supportsMetadata = false,
    supportsDownload = false,
    supportsLyrics = false,
    supportsEnrichment = false,
    supportsUrlHandler = false,
    searchEnabled = false,
    urlHandlerEnabled = false,
    roles = AndroidExtensionRoles(
        metadata = false,
        download = false,
        lyrics = false,
        enrichment = false,
        urlHandler = false,
    ),
    selectedQuality = null,
    qualityOptions = emptyList(),
    settingsFields = emptyList(),
    settings = emptyList(),
    populatedSecretKeys = emptyList(),
    requiresSignedSession = false,
    sessionPresent = false,
    sessionAuthenticated = false,
    sessionExpiresAt = null,
    pendingAuthUrl = null,
    actions = emptyList(),
)

/**
 * Typed extensions registry, installation, configuration, search, session maintenance,
 * verification, and diagnostics seam.
 */
interface ExtensionsGateway {
    suspend fun extensionsSnapshot(): AndroidExtensionsSnapshot = emptyExtensionsSnapshot()
    suspend fun extensionsAddRegistry(url: String, name: String?): AndroidExtensionCatalog =
        emptyExtensionCatalog()
    suspend fun extensionsRemoveRegistry(url: String): AndroidExtensionsSnapshot =
        emptyExtensionsSnapshot()
    suspend fun extensionsFetchRegistry(url: String): AndroidExtensionCatalog =
        emptyExtensionCatalog()
    suspend fun extensionsInstallFromRegistry(
        registryUrl: String,
        extId: String,
    ): AndroidInstalledExtension = emptyInstalledExtension(extId)
    suspend fun extensionsInstallFromBytes(bytes: ByteArray): AndroidInstalledExtension =
        emptyInstalledExtension()
    suspend fun extensionsUninstall(extId: String): AndroidExtensionsSnapshot =
        emptyExtensionsSnapshot()
    suspend fun extensionsUpdateConfig(
        extId: String,
        enabled: Boolean,
        roles: AndroidExtensionRoles,
        selectedQuality: String?,
        settings: List<AndroidExtensionSettingEntry>,
    ): AndroidInstalledExtension = emptyInstalledExtension(extId)
    suspend fun extensionsSetPriority(
        kind: AndroidExtensionRoleKind,
        orderedIds: List<String>,
    ): AndroidExtensionsSnapshot = emptyExtensionsSnapshot()
    suspend fun extensionsSetAllowLocalNetwork(allow: Boolean): AndroidExtensionsSnapshot =
        emptyExtensionsSnapshot()
    suspend fun extensionsRunAction(extId: String, action: String): AndroidExtensionActionResult =
        AndroidExtensionActionResult(ok = false, message = null, summary = "null", detailJson = null)
    suspend fun extensionsSearch(
        extId: String,
        query: String,
        filter: String?,
        limit: UInt,
    ): List<AndroidTrack> = emptyList()
    suspend fun extensionsStartVerification(extId: String): AndroidPendingExtensionVerification? = null
    suspend fun extensionsPendingVerification(extId: String?): AndroidPendingExtensionVerification? = null
    suspend fun extensionsCompleteGrant(extId: String, grantOrUrl: String): AndroidExtensionsSnapshot =
        emptyExtensionsSnapshot()
    suspend fun extensionsClearSession(extId: String): AndroidExtensionsSnapshot =
        emptyExtensionsSnapshot()
    suspend fun extensionsMaintainSessions(
        allowInteractive: Boolean,
        canOfferInteractive: Boolean,
    ): AndroidExtensionMaintenanceReport = AndroidExtensionMaintenanceReport(
        hasSignedSessionExtension = false,
        pendingVerification = null,
        refreshedIds = emptyList(),
        failedIds = emptyList(),
    )
    suspend fun extensionsLogs(): List<AndroidExtensionLogEntry> = emptyList()
    suspend fun extensionsClearLogs() {}
}

/**
 * Composite composition-root interface backed by [NativeSonataEngineGateway].
 * Controllers, helpers, services, and UI screens depend only on the narrow capability
 * interface(s) they actually invoke.
 */
interface SonataEngineGateway :
    CatalogAuthGateway,
    MediaStreamGateway,
    ServersGateway,
    PersonalStatsGateway,
    AutomixGateway,
    ExtensionsGateway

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

    override suspend fun searchCatalog(query: String): AndroidHomeShelf = engine.searchCatalog(query)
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

    override suspend fun readLocalTrackTags(
        filePath: String,
    ): uniffi.sonata_android.AndroidLocalTrackTags? {
        if (filePath.isBlank()) return null
        return runSuspendCatching { engine.readLocalTrackTags(filePath) }.getOrNull()
    }

    override suspend fun writeLocalTrackTags(
        filePath: String,
        tags: uniffi.sonata_android.AndroidLocalTrackTags,
        coverBytes: ByteArray?,
        removeCover: Boolean,
    ): Result<Unit> = runSuspendCatching {
        engine.writeLocalTrackTags(
            filePath = filePath,
            tags = tags,
            coverBytes = coverBytes,
            removeCover = removeCover,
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

    override suspend fun resolveFallbackArtworkUrl(track: AndroidTrack): String? =
        engine.resolveFallbackArtworkUrl(track)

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

    override suspend fun verifyListenBrainz(token: String, username: String): AndroidScrobbleCheckResult =
        engine.verifyListenbrainz(token, username)

    override suspend fun verifyLastFm(
        apiKey: String,
        apiSecret: String,
        sessionKey: String,
        username: String,
    ): AndroidScrobbleCheckResult = engine.verifyLastfm(apiKey, apiSecret, sessionKey, username)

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

    override suspend fun recordPlayOutcome(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        localHour: UByte?,
        manualSelect: Boolean,
        playedAtUnix: ULong?,
    ) = engine.recordPlayOutcome(track, sourceTag, playedSecs, localHour, manualSelect, playedAtUnix)

    override suspend fun getPersonalMixes(
        candidates: List<AndroidTrack>,
        likedTrackIds: List<String>,
        dislikedTrackIds: List<String>,
        localHour: UByte?,
        forceRefresh: Boolean,
        scopeKey: String,
        clapEnabled: Boolean,
    ): List<uniffi.sonata_android.AndroidPersonalMix> = engine.getPersonalMixes(
        candidates = candidates,
        likedTrackIds = likedTrackIds,
        dislikedTrackIds = dislikedTrackIds,
        localHour = localHour,
        forceRefresh = forceRefresh,
        scopeKey = scopeKey,
        clapEnabled = clapEnabled,
    )

    override suspend fun refreshPersonalMix(
        mixId: String,
        candidates: List<AndroidTrack>,
        likedTrackIds: List<String>,
        dislikedTrackIds: List<String>,
        localHour: UByte?,
        scopeKey: String,
        clapEnabled: Boolean,
    ): uniffi.sonata_android.AndroidPersonalMix? = engine.refreshPersonalMix(
        mixId = mixId,
        candidates = candidates,
        likedTrackIds = likedTrackIds,
        dislikedTrackIds = dislikedTrackIds,
        localHour = localHour,
        scopeKey = scopeKey,
        clapEnabled = clapEnabled,
    )

    override suspend fun syncTrackFeedback(
        trackId: String,
        title: String,
        artist: String,
        liked: Boolean,
        disliked: Boolean,
    ) = engine.syncTrackFeedback(trackId, title, artist, liked, disliked)

    override suspend fun checkpointStatsDb() = engine.checkpointStatsDb()

    override suspend fun excludeFromMixes(scope: String, key: String, displayLabel: String) =
        engine.excludeFromMixes(scope, key, displayLabel)

    override suspend fun removeMixExclusion(scope: String, key: String) =
        engine.removeMixExclusion(scope, key)

    override suspend fun listMixExclusions(): List<uniffi.sonata_android.AndroidMixExclusion> =
        engine.listMixExclusions()

    override suspend fun isMixHistoryPaused(): Boolean = engine.isMixHistoryPaused()

    override suspend fun setMixHistoryPaused(paused: Boolean) = engine.setMixHistoryPaused(paused)

    override suspend fun clearMixHistory() = engine.clearMixHistory()

    override suspend fun getCachedTrackAnalysis(trackId: String): AndroidTrackAnalysis? =
        engine.getCachedTrackAnalysis(trackId)

    override suspend fun saveTrackAnalysis(analysis: AndroidTrackAnalysis) =
        engine.saveTrackAnalysis(analysis)

    override suspend fun saveTrackAnalysisWithKey(
        analysis: AndroidTrackAnalysis,
        canonicalKey: String,
    ) = engine.saveTrackAnalysisWithKey(analysis, canonicalKey)

    override suspend fun computeSonataMel(monoPcm22050Le: ByteArray): AndroidSonataMel =
        engine.computeSonataMel(monoPcm22050Le)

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

    override fun canonicalTrackKey(title: String, artist: String): String =
        engine.canonicalTrackKey(title, artist)

    override suspend fun syncLikedTracksBatch(tracks: List<AndroidTrack>): UInt =
        engine.syncLikedTracksBatch(tracks)

    override suspend fun getTasteClusterSummary(scope: String): AndroidTasteClusterSummary? =
        engine.getTasteClusterSummary(scope)

    override suspend fun updateTasteClusterFromEvent(
        trackId: String,
        outcome: String,
        playedSecs: ULong,
    ) = engine.updateTasteClusterFromEvent(trackId, outcome, playedSecs)

    override suspend fun updateMixBanditReward(
        clusterId: Long,
        reward: Float,
    ) = engine.updateMixBanditReward(clusterId, reward)

    override suspend fun getHfModelsStatus(verifyHashes: Boolean): List<AndroidHfModelStatus> =
        engine.getHfModelsStatus(verifyHashes)

    override suspend fun syncHfModels(force: Boolean): List<AndroidHfUpdateResult> =
        engine.syncHfModels(force)

    override suspend fun downloadOrUpdateHfModel(
        kind: String,
        force: Boolean,
    ): AndroidHfUpdateResult? = engine.downloadOrUpdateHfModel(kind, force)

    override suspend fun computeClapMelFeatures(
        pcmMono: List<Float>,
        sampleRate: UInt,
    ): AndroidSonataMel {
        val mel = engine.computeClapMelFeatures(pcmMono, sampleRate)
        val buf = java.nio.ByteBuffer.allocate(mel.data.size * 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (v in mel.data) {
            buf.putFloat(v)
        }
        return AndroidSonataMel(frames = mel.frames, nMels = mel.nMels, data = buf.array())
    }

    override suspend fun saveClapEmbedding(
        trackId: String,
        canonicalKey: String,
        analysis: AndroidClapAnalysis,
    ) = engine.saveClapEmbedding(trackId, canonicalKey, analysis)

    override suspend fun getClapEmbedding(trackId: String): AndroidClapAnalysis? =
        engine.getClapEmbedding(trackId)

    override suspend fun finishBeatThisAndVadAnalysis(
        monoPcm22050Le: ByteArray,
        beatLogits: List<Float>,
        downbeatLogits: List<Float>,
        vadProbs: List<Float>,
        durationSecs: Double,
    ): BeatThisVadAnalysisResult {
        val rms = engine.computeIntroOutroAndRms(monoPcm22050Le, emptyList(), durationSecs)
        val vadFrameSecs = if (vadProbs.isNotEmpty() && durationSecs > 0.0) {
            durationSecs / vadProbs.size.toDouble()
        } else {
            0.032
        }
        val decoded = engine.finishBeatThisAndVadAnalysis(
            trackId = "pending",
            durationSecs = durationSecs,
            loudnessRmsDb = rms.loudnessRmsDb,
            camelotKey = null,
            beatLogits = beatLogits,
            downbeatLogits = downbeatLogits,
            vadProbs = vadProbs,
            vadFrameSecs = vadFrameSecs,
        )
        return BeatThisVadAnalysisResult(
            bpm = decoded.bpm,
            beatsSecs = decoded.beatsSecs,
            downbeatsSecs = decoded.downbeatsSecs,
            vocalActivity = decoded.vocalActivity,
            introEndSecs = decoded.introEndSecs,
            outroStartSecs = decoded.outroStartSecs,
            loudnessRmsDb = decoded.loudnessRmsDb,
            camelotKey = decoded.camelotKey,
        )
    }

    override suspend fun getModelAnalysisCounts(): AndroidModelAnalysisCounts =
        engine.getModelAnalysisCounts()

    override suspend fun getDiscoverySeeds(): List<String> =
        engine.getDiscoverySeeds(maxSeeds = 12u).map { it.canonicalKey }

    override suspend fun syncDiscoveryCandidates(
        candidates: List<AndroidTrack>,
        source: String,
    ): UInt = engine.syncDiscoveryCandidates(force = false, maxSeeds = 12u, maxCandidates = 120u)

    override suspend fun listPendingDiscoveryItems(limit: UInt): List<PendingDiscoveryRef> =
        engine.listPendingDiscoveryCandidates(limit).map {
            PendingDiscoveryRef(
                candidateKey = it.candidateKey,
                title = it.title,
                artist = it.artist,
            )
        }

    override suspend fun markDiscoveryCandidateResolved(
        candidateId: String,
        trackId: String?,
    ) {
        if (!trackId.isNullOrBlank()) {
            engine.markDiscoveryCandidateResolved(candidateId, trackId, "")
        } else {
            engine.markDiscoveryCandidateNotFound(candidateId)
        }
    }

    override suspend fun recordMixExposureEntries(
        mixId: String,
        entries: List<Pair<String, String>>,
    ) {
        for ((trackId, canonicalKey) in entries) {
            engine.recordMixExposure(mixId, trackId, canonicalKey.ifBlank { trackId }, "shown")
        }
    }

    override suspend fun recordMixExposure(
        mixId: String,
        trackIds: List<String>,
    ) {
        recordMixExposureEntries(mixId, trackIds.map { it to it })
    }

    override suspend fun extensionsSnapshot(): AndroidExtensionsSnapshot = engine.extensionsSnapshot()

    override suspend fun extensionsAddRegistry(
        url: String,
        name: String?,
    ): AndroidExtensionCatalog = engine.extensionsAddRegistry(url, name)

    override suspend fun extensionsRemoveRegistry(url: String): AndroidExtensionsSnapshot =
        engine.extensionsRemoveRegistry(url)

    override suspend fun extensionsFetchRegistry(url: String): AndroidExtensionCatalog =
        engine.extensionsFetchRegistry(url)

    override suspend fun extensionsInstallFromRegistry(
        registryUrl: String,
        extId: String,
    ): AndroidInstalledExtension = engine.extensionsInstallFromRegistry(registryUrl, extId)

    override suspend fun extensionsInstallFromBytes(bytes: ByteArray): AndroidInstalledExtension =
        engine.extensionsInstallFromBytes(bytes)

    override suspend fun extensionsUninstall(extId: String): AndroidExtensionsSnapshot =
        engine.extensionsUninstall(extId)

    override suspend fun extensionsUpdateConfig(
        extId: String,
        enabled: Boolean,
        roles: AndroidExtensionRoles,
        selectedQuality: String?,
        settings: List<AndroidExtensionSettingEntry>,
    ): AndroidInstalledExtension =
        engine.extensionsUpdateConfig(extId, enabled, roles, selectedQuality, settings)

    override suspend fun extensionsSetPriority(
        kind: AndroidExtensionRoleKind,
        orderedIds: List<String>,
    ): AndroidExtensionsSnapshot = engine.extensionsSetPriority(kind, orderedIds)

    override suspend fun extensionsSetAllowLocalNetwork(allow: Boolean): AndroidExtensionsSnapshot =
        engine.extensionsSetAllowLocalNetwork(allow)

    override suspend fun extensionsRunAction(
        extId: String,
        action: String,
    ): AndroidExtensionActionResult = engine.extensionsRunAction(extId, action)

    override suspend fun extensionsSearch(
        extId: String,
        query: String,
        filter: String?,
        limit: UInt,
    ): List<AndroidTrack> = engine.extensionsSearch(extId, query, filter, limit)

    override suspend fun extensionsStartVerification(
        extId: String,
    ): AndroidPendingExtensionVerification? = engine.extensionsStartVerification(extId)

    override suspend fun extensionsPendingVerification(
        extId: String?,
    ): AndroidPendingExtensionVerification? = engine.extensionsPendingVerification(extId)

    override suspend fun extensionsCompleteGrant(
        extId: String,
        grantOrUrl: String,
    ): AndroidExtensionsSnapshot = engine.extensionsCompleteGrant(extId, grantOrUrl)

    override suspend fun extensionsClearSession(extId: String): AndroidExtensionsSnapshot =
        engine.extensionsClearSession(extId)

    override suspend fun extensionsMaintainSessions(
        allowInteractive: Boolean,
        canOfferInteractive: Boolean,
    ): AndroidExtensionMaintenanceReport =
        engine.extensionsMaintainSessions(allowInteractive, canOfferInteractive)

    override suspend fun extensionsLogs(): List<AndroidExtensionLogEntry> =
        engine.extensionsLogs()

    override suspend fun extensionsClearLogs() =
        engine.extensionsClearLogs()
}

fun AudioQualityTier.toAndroidAudioQualityTier(): AndroidAudioQualityTier = when (this) {
    AudioQualityTier.LOSSLESS -> AndroidAudioQualityTier.LOSSLESS
    AudioQualityTier.HIGH -> AndroidAudioQualityTier.HIGH
    AudioQualityTier.MEDIUM -> AndroidAudioQualityTier.MEDIUM
    AudioQualityTier.LOW -> AndroidAudioQualityTier.LOW
}
