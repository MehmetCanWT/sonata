/*
 * Domain controller owning Home/Explore/Radio feed loading with rate-limit backoff,
 * mood chips & category browsing, and multi-source debounced Search (SearchUiState + HomeExploreUiState).
 */
package dev.sonata.android.viewmodel

import android.os.SystemClock
import android.util.Log
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.CacheFreshness
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.HomeFeedSwrCache
import dev.sonata.android.data.InFlightCoalescer
import dev.sonata.android.data.LocalAudioTrack
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.PageCacheCodecs
import dev.sonata.android.data.PageCacheKind
import dev.sonata.android.data.PageCacheStore
import dev.sonata.android.data.SearchCacheSnapshot
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.ShelvesCacheSnapshot
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.playback.RateLimitPolicy
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.localizeMoodTitle
import dev.sonata.android.ui.i18n.sourcesStrings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.sonata_android.AndroidExploreFeed
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSearchResult
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal class SearchAndExploreController(
    private val env: CoreControllerEnv,
    private val slices: SharedStateSlices,
    private val downloadsPort: DownloadsPort,
    private val libraryActionsPort: LibraryActionsPort,
    private val playbackActionsPort: PlaybackActionsPort,
    private val sourcesPort: SourcesPort,
    private val navigationPort: NavigationUiPort,
    private val sessionCoordinatorProvider: () -> SessionCoordinator,
    private val onHomeProfileFetched: (uniffi.sonata_android.AndroidAccountProfile?) -> Unit = {},
    private val signedInHintProvider: () -> Boolean = { false },
    private val signedInHintRecorder: (Boolean) -> Unit = {},
    private val languageCodeProvider: () -> String = { "en" },
) : SearchExplorePort, SessionSearchExploreTarget {
    private val scope get() = env.scope
    private val ioDispatcher get() = env.ioDispatcher
    private val mainDispatcher get() = env.mainDispatcher
    private val preferences get() = env.preferences
    private suspend fun catalogAuthProvider(): CatalogAuthGateway? = env.engineAccess.requireCatalogAuthOrNull()
    private suspend fun mediaProvider(): MediaStreamGateway? = env.engineAccess.requireMediaStreamOrNull()
    private suspend fun serversGatewayProvider(): ServersGateway? = env.engineAccess.requireServersOrNull()
    private suspend fun extensionsProvider(): ExtensionsGateway? = env.engineAccess.requireExtensionsOrNull()
    private fun engineUnavailableMessage(): String = env.engineAccess.engineUnavailableMessage()
    private fun ensureEngineBootstrapIfFailed() = env.engineAccess.ensureBootstrapIfNeeded()
    private fun engineInitFailedProvider(): Boolean = env.engineAccess.engineInitFailed
    private fun stringsProvider(): SonataStrings = env.stringsProvider()
    private fun statusEmitter(message: String) = env.emitStatus(message)
    private fun serversProvider(): List<AndroidServerProfile> = slices.serversState.value.servers
    private fun localTracksProvider(): List<LocalAudioTrack> = slices.serversState.value.localMusicLibrary.tracks
    private fun downloadedTracksProvider(): List<AndroidTrack> =
        slices.downloads.value.map { downloadsPort.downloadedRecordToTrack(it) }
    private fun dislikedTrackIdsProvider(): Set<String> = slices.libraryState.value.dislikedTrackIds
    private fun lastPlayedProvider(): List<AndroidTrack> = slices.lastPlayedTracks.value
    private fun activeProviderKeyProvider(): String = slices.authState.value.activeProvider.toKey()
    private fun onHomeLibraryPlaylistsFetched(playlists: List<AndroidPlaylist>?) =
        libraryActionsPort.applyFetchedRemotePlaylists(playlists)
    private fun onHomeLikedTracksFetched(likedTracks: List<AndroidTrack>) =
        libraryActionsPort.reconcileAndApplyHomeLikedTracks(likedTracks)
    private fun onHomeHistoryFetched(history: List<AndroidTrack>) =
        libraryActionsPort.mergeYtmListeningHistory(history)
    private fun onHomeSavedAlbumsAndArtistsFetched(albums: List<AndroidHomeCard>, artists: List<AndroidHomeCard>) =
        libraryActionsPort.applyFetchedSavedAlbumsAndFollowedArtists(albums, artists)
    private fun onHomeDisplayShelvesUpdated(displayShelves: List<AndroidHomeShelf>) =
        libraryActionsPort.refreshRecentArtistCardsForShelves(displayShelves)
    private fun onPersonalOnlyFeedCleared() = sessionCoordinatorProvider().onPersonalOnlyFeedCleared()
    private fun onEnsureActiveTrackFromHome(firstTracks: List<AndroidTrack>) =
        playbackActionsPort.ensureFallbackActiveTrackFromHome(firstTracks)
    private fun onScheduleWarmupAndPrefetch(displayShelves: List<AndroidHomeShelf>) =
        playbackActionsPort.scheduleWarmupAndPrefetchFromHome(displayShelves)
    private fun onPrefetchSearchResults(tracks: List<AndroidTrack>) =
        playbackActionsPort.prefetchStreams(tracks, delayMs = 1_500L)
    private fun onCancelPrefetch() = playbackActionsPort.cancelPrefetch()
    private fun onPrepareSearchNavigation() {
        navigationPort.navigateToSearchTab()
        libraryActionsPort.closeCollection()
        playbackActionsPort.hideLyricsOnTabSwitch()
    }
    private fun onPrepareMoodNavigation() {
        libraryActionsPort.closeCollection()
        playbackActionsPort.hideLyricsOnTabSwitch()
    }
    private fun onScanLocalMusic() = sourcesPort.scanLocalMusic()
    private fun onExtensionVerificationRequired(extId: String, authUrl: String) =
        navigationPort.requestExtensionVerification(extId, authUrl, retrySearch = true)

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private val _homeExploreState = MutableStateFlow(HomeExploreUiState())
    val homeExploreState: StateFlow<HomeExploreUiState> = _homeExploreState.asStateFlow()

    @Volatile private var lastHomeExploreFetchAtMs: Long = 0L
    @Volatile private var lastRadioFetchAtMs: Long = 0L
    @Volatile private var rateLimitBackoffUntilMs: Long = 0L
    @Volatile private var homeFetchInFlight: Boolean = false
    @Volatile private var radioFetchInFlight: Boolean = false
    @Volatile private var fullHomeShelves: List<AndroidHomeShelf> = emptyList()
    private val homeFetchSequence = AtomicLong(0L)
    private val homeCoalescer = InFlightCoalescer<String, List<AndroidHomeShelf>>()
    private val exploreCoalescer = InFlightCoalescer<String, AndroidExploreFeed>()
    private val mixCoalescer = InFlightCoalescer<String, List<AndroidHomeShelf>>()
    private val moodCategoryCoalescer = InFlightCoalescer<String, List<AndroidHomeShelf>>()
    private val searchCoalescer = InFlightCoalescer<String, AndroidHomeShelf>()

    private fun currentLangCode(): String =
        languageCodeProvider().trim().lowercase(Locale.ROOT).ifEmpty { "en" }

    private var refreshJob: Job? = null
    private var radioRefreshJob: Job? = null
    private var homeMoodChipJob: Job? = null
    private var moodCategoryJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var searchJob: Job? = null

    override fun handleRateLimitIfNeeded(err: Throwable) {
        val backoffMs = RateLimitPolicy.backoffMsFor(err, RATE_LIMIT_BACKOFF_MS) ?: return
        rateLimitBackoffUntilMs = SystemClock.elapsedRealtime() + backoffMs
        Log.w(
            "SonataRateLimit",
            "Typed RateLimited received; backing off feed requests for ${backoffMs / 1000}s",
        )
    }

    private fun SearchUiState.clearResults() = copy(
        tracks = emptyList(),
        catalogCards = emptyList(),
        listTitle = "",
        loading = false,
        serverSearchResult = null,
        serverSearchLoading = false,
        extensionSearchError = null,
    )

    fun onQueryChange(newQuery: String) {
        searchDebounceJob?.cancel()
        searchJob?.cancel()
        _searchState.update { it.clearResults().copy(query = newQuery) }
    }

    fun searchDebounced(newQuery: String) {
        onQueryChange(newQuery)
        if (newQuery.trim().length < 2) return
        _searchState.update { it.copy(loading = true) }
        searchDebounceJob = scope.launch(mainDispatcher) {
            delay(320L)
            searchDebounceJob = null
            search(overrideQuery = null)
        }
    }

    fun removeRecentSearch(q: String) {
        _searchState.update { state ->
            state.copy(recentSearches = state.recentSearches.filterNot { it == q })
        }
    }

    fun clearRecentSearches() {
        _searchState.update { it.copy(recentSearches = emptyList()) }
    }

    fun refreshAvailableExtensionProviders() {
        scope.launch(ioDispatcher) {
            val extensions = extensionsProvider() ?: return@launch
            val snapshot = runSuspendCatching { extensions.extensionsSnapshot() }.getOrNull() ?: return@launch
            val providers = snapshot.installed
                .filter { it.enabled && it.roles.metadata && it.id.isNotBlank() }
                .map { ext ->
                    SearchExtensionProvider(
                        id = ext.id.trim(),
                        displayName = ext.displayName.ifBlank { ext.id.trim() },
                    )
                }
            _searchState.update { state ->
                val validSelected = state.selectedExtensionProviderId?.takeIf { sel ->
                    providers.any { it.id == sel }
                }
                state.copy(
                    availableExtensionProviders = providers,
                    selectedExtensionProviderId = validSelected,
                )
            }
        }
    }

    fun selectExtensionProvider(extId: String?) {
        val current = _searchState.value
        val normalized = extId?.takeIf { id -> current.availableExtensionProviders.any { it.id == id } }
        if (current.selectedExtensionProviderId == normalized) return
        onQueryChange(current.query)
        _searchState.update { it.copy(selectedExtensionProviderId = normalized) }
        if (current.query.trim().length >= 2) {
            search(overrideQuery = current.query)
        }
    }

    override fun search(overrideQuery: String?) {
        val q = (overrideQuery ?: _searchState.value.query).trim()
        if (q.isEmpty()) return
        onCancelPrefetch()
        searchDebounceJob?.cancel()
        searchJob?.cancel()
        val providerKey = activeProviderKeyProvider()
        val selectedExtAtStart = _searchState.value.selectedExtensionProviderId
        _searchState.update { it.clearResults().copy(query = overrideQuery?.trim() ?: it.query, loading = true) }
        searchJob = scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: run {
                val msg = engineUnavailableMessage()
                _searchState.update { it.copy(loading = false, serverSearchLoading = false) }
                statusEmitter(msg)
                return@launch
            }
            if (!isActive || providerKey != activeProviderKeyProvider()) return@launch
            val s = stringsProvider()
            val currentSettings = preferences.state.value
            val personalOnly = currentSettings.personalOnlyMode
            val includeJioSaavn = currentSettings.effectiveJioSaavnEnabled()
            val hasEnabledServers = serversProvider().any { it.enabled }
            onPrepareSearchNavigation()
            _searchState.update { state ->
                val updatedHistory = (listOf(q) + state.recentSearches.filterNot { it.equals(q, ignoreCase = true) }).take(12)
                state.copy(
                    recentSearches = updatedHistory,
                    loading = !personalOnly || !selectedExtAtStart.isNullOrBlank(),
                    serverSearchLoading = hasEnabledServers && selectedExtAtStart.isNullOrBlank(),
                )
            }
            statusEmitter(s.searchingQueryStatus(q))

            val localMatches = if (currentSettings.localMusicEnabled) {
                localTracksProvider()
                    .filter {
                        it.title.contains(q, ignoreCase = true) ||
                            it.artist.contains(q, ignoreCase = true) ||
                            it.album.contains(q, ignoreCase = true)
                    }
                    .map { it.toAndroidTrack() }
            } else {
                emptyList()
            }
            val downloadMatches = if (personalOnly) {
                emptyList()
            } else {
                downloadedTracksProvider().filter {
                    it.title.contains(q, ignoreCase = true) ||
                        it.artist.contains(q, ignoreCase = true) ||
                        it.album.contains(q, ignoreCase = true)
                }
            }
            val offlinePool = (localMatches + downloadMatches).distinctBy { it.id }

            val selectedExtId = selectedExtAtStart
            if (!selectedExtId.isNullOrBlank()) {
                val providerLabel = _searchState.value.availableExtensionProviders
                    .firstOrNull { it.id == selectedExtId }
                    ?.displayName
                    ?: selectedExtId
                var extError: Throwable? = null
                val extTracks = withTimeoutOrNull(45_000L) {
                    val extensions = extensionsProvider() ?: return@withTimeoutOrNull emptyList()
                    runSuspendCatching { extensions.extensionsSearch(selectedExtId, q, "track", 30u) }
                        .onFailure {
                            extError = it
                            Log.w("SonataExtSearch", "ext=$selectedExtId query=$q failed: ${it.message}", it)
                        }
                        .getOrNull()
                }.orEmpty()
                if (!isActive) return@launch
                Log.i("SonataExtSearch", "ext=$selectedExtId query=$q returned ${extTracks.size} tracks (err=${extError?.message})")
                val errMsg = extError?.message.orEmpty().lowercase()
                val needsVerifyCheck = errMsg.contains("verify_required") ||
                    errMsg.contains("verification_required") ||
                    errMsg.contains("verification required") ||
                    extTracks.isEmpty()
                if (needsVerifyCheck) {
                    val pending = extensionsProvider()?.let { extensions ->
                        runSuspendCatching { extensions.extensionsPendingVerification(selectedExtId) }.getOrNull()
                    }
                    val authUrl = pending?.authUrl.orEmpty()
                    if (authUrl.isNotBlank()) {
                        onExtensionVerificationRequired(selectedExtId, authUrl)
                    }
                }
                _searchState.update { state ->
                    if (state.query.trim() == q && state.selectedExtensionProviderId == selectedExtId) {
                        state.copy(
                            loading = false,
                            serverSearchLoading = false,
                            tracks = extTracks,
                            listTitle = "$providerLabel: $q",
                            extensionSearchError = extError?.message,
                        )
                    } else {
                        state
                    }
                }
                if (_searchState.value.query.trim() == q) {
                    statusEmitter(
                        if (extError != null && extTracks.isEmpty()) {
                            extError?.message ?: s.songsFoundCount(0)
                        } else {
                            s.songsFoundCount(extTracks.size)
                        },
                    )
                }
                return@launch
            }

            if (q.startsWith("ext:", ignoreCase = true)) {
                val rest = q.substring(4)
                val spaceIdx = rest.indexOf(' ')
                if (spaceIdx > 0) {
                    val targetExtId = rest.substring(0, spaceIdx).trim()
                    val extQuery = rest.substring(spaceIdx + 1).trim()
                    if (targetExtId.isNotEmpty() && extQuery.isNotEmpty()) {
                        val extTracks = withTimeoutOrNull(8_000L) {
                            val extensions = extensionsProvider() ?: return@withTimeoutOrNull emptyList()
                            runSuspendCatching { extensions.extensionsSearch(targetExtId, extQuery, null, 25u) }.getOrNull()
                        }.orEmpty()
                        if (!isActive) return@launch
                        _searchState.update { state ->
                            if (state.query.trim() == q) {
                                state.copy(
                                    loading = false,
                                    serverSearchLoading = false,
                                    tracks = extTracks,
                                    listTitle = "$targetExtId: $extQuery",
                                )
                            } else {
                                state
                            }
                        }
                        if (_searchState.value.query.trim() == q) {
                            statusEmitter(s.songsFoundCount(extTracks.size))
                        }
                        return@launch
                    }
                }
            }

            if (personalOnly) {
                val srvResult = serversGatewayProvider()?.let { queryAllServers(it, q, hasEnabledServers) }
                if (!isActive) return@launch
                val combinedPersonal = (localMatches + srvResult?.tracks.orEmpty()).distinctBy { it.id }
                _searchState.update { state ->
                    if (state.query.trim() == q) {
                        state.copy(
                            loading = false,
                            serverSearchLoading = false,
                            serverSearchResult = srvResult,
                            tracks = combinedPersonal,
                            listTitle = s.searchResultsHeader(q),
                        )
                    } else {
                        state
                    }
                }
                if (_searchState.value.query.trim() == q) {
                    statusEmitter(s.songsFoundCount(combinedPersonal.size))
                }
                return@launch
            }

            val canUseSearchCache = !personalOnly &&
                selectedExtAtStart.isNullOrBlank() &&
                !q.startsWith("ext:", ignoreCase = true)
            val searchCacheKey = if (canUseSearchCache) {
                PageCacheStore.buildKey(
                    provider = providerKey,
                    signedIn = signedInHintProvider(),
                    langCode = currentLangCode(),
                    kind = PageCacheKind.SEARCH,
                    id = q.lowercase(Locale.ROOT),
                )
            } else {
                null
            }
            val cachedSearchEntry = searchCacheKey?.let { key ->
                HomeFeedSwrCache.storeOrNull()?.get(key, PageCacheKind.SEARCH)
            }
            val cachedSearchSnap = cachedSearchEntry
                ?.let { entry -> PageCacheCodecs.decodeSearchSnapshot(entry.payload) }
                ?.takeIf { it.tracks.isNotEmpty() || it.catalogCards.isNotEmpty() }
            if (cachedSearchSnap != null) {
                val cachedTitle = cachedSearchSnap.listTitle.ifBlank { s.searchResultsHeader(q) }
                _searchState.update { state ->
                    if (state.query.trim() == q) {
                        state.copy(
                            loading = false,
                            tracks = cachedSearchSnap.tracks,
                            catalogCards = cachedSearchSnap.catalogCards,
                            listTitle = cachedTitle,
                        )
                    } else {
                        state
                    }
                }
                if (_searchState.value.query.trim() == q) {
                    statusEmitter(
                        if (cachedSearchSnap.tracks.isEmpty() && cachedSearchSnap.catalogCards.isNotEmpty()) {
                            cachedTitle
                        } else {
                            s.songsFoundCount(cachedSearchSnap.tracks.size)
                        },
                    )
                    onPrefetchSearchResults(cachedSearchSnap.tracks.take(2))
                }
                if (cachedSearchEntry?.freshness == CacheFreshness.FRESH) {
                    if (hasEnabledServers) {
                        val srvResult = serversGatewayProvider()?.let { queryAllServers(it, q, true) }
                        if (!isActive) return@launch
                        _searchState.update { state ->
                            if (state.query.trim() == q) {
                                state.copy(serverSearchResult = srvResult, serverSearchLoading = false)
                            } else {
                                state
                            }
                        }
                    }
                    return@launch
                }
            }

            val serverJob = if (hasEnabledServers) {
                launch {
                    val srvResult = serversGatewayProvider()?.let { queryAllServers(it, q, true) }
                    if (!isActive) return@launch
                    _searchState.update { state ->
                        if (state.query.trim() == q) {
                            state.copy(serverSearchResult = srvResult, serverSearchLoading = false)
                        } else {
                            state
                        }
                    }
                }
            } else {
                null
            }
            val (catalogResult, jioTracks, extTracks) = coroutineScope {
                val catalogDeferred = async {
                    runSuspendCatching {
                        if (searchCacheKey != null) {
                            searchCoalescer.getOrAwait(searchCacheKey) { engine.searchCatalog(q) }
                        } else {
                            engine.searchCatalog(q)
                        }
                    }
                }
                val jioDeferred = if (includeJioSaavn) {
                    async {
                        val media = mediaProvider() ?: return@async emptyList<AndroidTrack>()
                        withTimeoutOrNull(4_000L) {
                            runSuspendCatching { media.searchJiosaavn(q, 6u) }.getOrNull()
                        }.orEmpty()
                    }
                } else {
                    null
                }
                val extDeferred = async {
                    val extensions = extensionsProvider() ?: return@async emptyList<AndroidTrack>()
                    withTimeoutOrNull(5_000L) {
                        queryEnabledMetadataExtensions(extensions, q)
                    }.orEmpty()
                }
                Triple(
                    catalogDeferred.await(),
                    jioDeferred?.await().orEmpty(),
                    extDeferred.await(),
                )
            }
            if (!isActive || providerKey != activeProviderKeyProvider()) {
                serverJob?.cancel()
                return@launch
            }
            catalogResult
                .onSuccess { shelf ->
                    val catalogTracks = shelf.tracks
                    val merged = if (jioTracks.isEmpty() && extTracks.isEmpty()) {
                        (catalogTracks + offlinePool).distinctBy { it.id }
                    } else {
                        val seenKeys = catalogTracks.mapTo(HashSet()) {
                            "${it.title.trim().lowercase()}|${it.artist.trim().lowercase()}"
                        }
                        val extraExt = extTracks.filter { ext ->
                            seenKeys.add("${ext.title.trim().lowercase()}|${ext.artist.trim().lowercase()}")
                        }
                        val extraJio = jioTracks.filter { js ->
                            seenKeys.add("${js.title.trim().lowercase()}|${js.artist.trim().lowercase()}")
                        }
                        (extraExt + catalogTracks + extraJio + offlinePool).distinctBy { it.id }
                    }
                    val resolvedListTitle = s.searchResultsHeader(q)
                    val searchChanged = if (searchCacheKey != null && (catalogTracks.isNotEmpty() || shelf.cards.isNotEmpty())) {
                        val payload = PageCacheCodecs.encodeSearchSnapshot(
                            SearchCacheSnapshot(
                                query = q,
                                tracks = merged,
                                catalogCards = shelf.cards,
                                listTitle = resolvedListTitle,
                            ),
                        )
                        HomeFeedSwrCache.storeOrNull()
                            ?.put(searchCacheKey, PageCacheKind.SEARCH, providerKey, payload)
                            ?.changed
                            ?: true
                    } else {
                        true
                    }
                    if (cachedSearchSnap == null || searchChanged) {
                        _searchState.update { state ->
                            if (state.query.trim() != q) return@update state
                            state.copy(
                                loading = false,
                                tracks = merged,
                                catalogCards = shelf.cards,
                                listTitle = resolvedListTitle,
                            )
                        }
                        if (_searchState.value.query.trim() == q) {
                            val statusText = if (merged.isEmpty() && shelf.cards.isNotEmpty()) {
                                resolvedListTitle
                            } else if (providerKey == "ytm" && includeJioSaavn && jioTracks.isNotEmpty()) {
                                s.songsFoundYtmJioCount(merged.size)
                            } else {
                                s.songsFoundCount(merged.size)
                            }
                            statusEmitter(statusText)
                            onPrefetchSearchResults(catalogTracks.take(2))
                        }
                    }
                }
                .onFailure { err ->
                    val fallback = (extTracks + jioTracks + offlinePool).distinctBy { it.id }
                    if (fallback.isNotEmpty()) {
                        _searchState.update { state ->
                            if (state.query.trim() != q) return@update state
                            state.copy(
                                loading = false,
                                tracks = fallback,
                                listTitle = s.searchResultsHeader(q),
                            )
                        }
                        if (_searchState.value.query.trim() == q) {
                            statusEmitter(s.songsFoundCount(fallback.size))
                        }
                    } else if (cachedSearchSnap == null) {
                        _searchState.update { state ->
                            if (state.query.trim() != q) return@update state
                            state.copy(loading = false)
                        }
                        if (_searchState.value.query.trim() == q) {
                            statusEmitter(s.searchErrorStatus(err.message.orEmpty()))
                        }
                    }
                }
        }
    }

    private suspend fun queryAllServers(
        engine: ServersGateway,
        query: String,
        hasEnabledServers: Boolean,
    ): AndroidServerSearchResult? {
        if (!hasEnabledServers) return null
        return withTimeoutOrNull(8_000L) {
            val rustSrv = runSuspendCatching { engine.searchAllServers(query, 20u) }.getOrNull()
            val smbServers = serversProvider().filter { it.enabled && it.kind == AndroidServerKind.SMB }
            if (smbServers.isEmpty()) {
                rustSrv
            } else {
                val smbResults = smbServers.mapNotNull { srv ->
                    runSuspendCatching { SmbClient.searchTracks(srv, query) }.getOrNull()
                }
                AndroidServerSearchResult(
                    tracks = (rustSrv?.tracks.orEmpty() + smbResults.flatMap { it.tracks }).distinctBy { it.id },
                    albums = (rustSrv?.albums.orEmpty() + smbResults.flatMap { it.albums }).distinctBy { it.id },
                    artists = (rustSrv?.artists.orEmpty() + smbResults.flatMap { it.artists }).distinctBy { it.id },
                    playlists = (rustSrv?.playlists.orEmpty() + smbResults.flatMap { it.playlists }).distinctBy { it.id },
                )
            }
        }
    }

    override fun loadHome(forceRefresh: Boolean) {
        if (forceRefresh) {
            ensureEngineBootstrapIfFailed()
            refreshJob?.cancel()
            lastHomeExploreFetchAtMs = 0L
            lastRadioFetchAtMs = 0L
            _homeExploreState.update { it.copy(selectedHomeMoodParams = null) }
        }
        refreshHomeAndExploreRateLimited(
            forceManual = true,
            showBlockingSpinner = forceRefresh || _homeExploreState.value.shelves.isEmpty(),
            forceBypassCooldown = forceRefresh,
        )
        refreshRadioRateLimited(forceManual = true)
    }

    override fun refreshHomeAndExploreRateLimited(
        forceManual: Boolean,
        showBlockingSpinner: Boolean,
        forceBypassCooldown: Boolean,
    ) {
        if (preferences.state.value.personalOnlyMode) {
            homeFetchInFlight = false
            _homeExploreState.update {
                it.copy(
                    loading = false,
                    refreshing = false,
                    shelves = emptyList(),
                    exploreShelves = emptyList(),
                    moodCategories = emptyList(),
                    homeMoodChips = emptyList(),
                    radioMixShelves = emptyList(),
                )
            }
            onPersonalOnlyFeedCleared()
            statusEmitter(sourcesStrings(preferences.state.value.appLanguage).personalOnlyModeBadge)
            onScanLocalMusic()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!forceBypassCooldown && (now < rateLimitBackoffUntilMs || homeFetchInFlight)) return
        val cooldown = if (forceManual) MANUAL_REFRESH_COOLDOWN_MS else AUTO_REFRESH_COOLDOWN_MS
        if (!forceBypassCooldown &&
            !showBlockingSpinner &&
            _homeExploreState.value.shelves.isNotEmpty() &&
            now - lastHomeExploreFetchAtMs < cooldown
        ) {
            return
        }
        if ((forceManual || forceBypassCooldown) && engineInitFailedProvider()) {
            ensureEngineBootstrapIfFailed()
        }
        val fetchSeq = homeFetchSequence.incrementAndGet()
        homeFetchInFlight = true
        refreshJob?.cancel()
        refreshJob = scope.launch(ioDispatcher) {
            try {
                val engine = catalogAuthProvider() ?: run {
                    _homeExploreState.update { it.copy(loading = false, refreshing = false) }
                    statusEmitter(engineUnavailableMessage())
                    return@launch
                }
                lastHomeExploreFetchAtMs = SystemClock.elapsedRealtime()
                _homeExploreState.update {
                    it.copy(
                        loading = showBlockingSpinner && it.shelves.isEmpty(),
                        refreshing = forceManual && !showBlockingSpinner,
                    )
                }
                val signedIn = runCatching { engine.isSignedIn() }.getOrDefault(false)
                val requestProviderKey = activeProviderKeyProvider()
                val reqLangCode = currentLangCode()
                val pageStore = HomeFeedSwrCache.storeOrNull()
                signedInHintRecorder(signedIn)

                val homeCacheKey = PageCacheStore.buildKey(requestProviderKey, signedIn, reqLangCode, PageCacheKind.HOME)
                val exploreCacheKey = PageCacheStore.buildKey(requestProviderKey, signedIn, reqLangCode, PageCacheKind.EXPLORE)
                val cachedHomeEntry = pageStore?.get(homeCacheKey, PageCacheKind.HOME)
                val cachedHomeSnap = cachedHomeEntry?.let { entry ->
                    PageCacheCodecs.decodeHomeSwrSnapshot(entry.payload)
                }?.takeIf { it.shelves.isNotEmpty() || it.exploreShelves.isNotEmpty() }
                if (cachedHomeSnap != null && _homeExploreState.value.shelves.isEmpty()) {
                    val disliked = dislikedTrackIdsProvider()
                    val cShelves = filterDislikedFromShelves(cachedHomeSnap.shelves, disliked)
                    val cExplore = filterDislikedFromShelves(cachedHomeSnap.exploreShelves, disliked)
                    if (cShelves.isNotEmpty()) fullHomeShelves = cShelves
                    val cFirstTracks = cShelves.firstOrNull { it.tracks.isNotEmpty() }?.tracks.orEmpty()
                    _homeExploreState.update { state ->
                        if (state.shelves.isNotEmpty()) state
                        else state.copy(
                            loading = false,
                            shelves = cShelves,
                            exploreShelves = if (state.exploreShelves.isEmpty()) cExplore else state.exploreShelves,
                            moodCategories = if (state.moodCategories.isEmpty()) cachedHomeSnap.moodCategories else state.moodCategories,
                            homeMoodChips = if (state.homeMoodChips.isEmpty()) cachedHomeSnap.homeMoodChips else state.homeMoodChips,
                            tracks = if (state.tracks.isEmpty()) cFirstTracks else state.tracks,
                        )
                    }
                    if (cShelves.isNotEmpty()) {
                        onEnsureActiveTrackFromHome(cFirstTracks)
                        onHomeDisplayShelvesUpdated(cShelves)
                    }
                }
                val skipHomeNetwork = !forceBypassCooldown &&
                    cachedHomeEntry?.freshness == CacheFreshness.FRESH &&
                    cachedHomeSnap?.shelves?.isNotEmpty() == true &&
                    _homeExploreState.value.shelves.isNotEmpty()

                val cachedExploreEntry = pageStore?.get(exploreCacheKey, PageCacheKind.EXPLORE)
                val cachedExploreSnap = cachedExploreEntry?.let { entry ->
                    PageCacheCodecs.decodeShelvesSnapshot(entry.payload)
                }?.takeIf { it.shelves.isNotEmpty() }
                if (cachedExploreSnap != null && _homeExploreState.value.exploreShelves.isEmpty()) {
                    val cExplore = filterDislikedFromShelves(cachedExploreSnap.shelves, dislikedTrackIdsProvider())
                    _homeExploreState.update { state ->
                        if (state.exploreShelves.isNotEmpty()) state else state.copy(exploreShelves = cExplore)
                    }
                }
                val skipExploreNetwork = !forceBypassCooldown &&
                    cachedExploreEntry?.freshness == CacheFreshness.FRESH &&
                    cachedExploreSnap != null &&
                    _homeExploreState.value.exploreShelves.isNotEmpty() &&
                    _homeExploreState.value.moodCategories.isNotEmpty()

                // Launch Home FIRST so Explore / playlists / history never contend with critical Home paint.
                val homeJob = if (skipHomeNetwork) {
                    _homeExploreState.update { it.copy(loading = false, refreshing = false) }
                    null
                } else launch {
                    runSuspendCatching { homeCoalescer.getOrAwait(homeCacheKey) { engine.fetchHomeFeed() } }
                        .onSuccess { rawShelves ->
                            lastHomeExploreFetchAtMs = SystemClock.elapsedRealtime()
                            val cleanedShelves = filterDislikedFromShelves(
                                SonataViewModel.normalizeAndMergeHomeShelves(rawShelves),
                                dislikedTrackIdsProvider(),
                            )
                            fullHomeShelves = cleanedShelves
                            val existingShelves = _homeExploreState.value.shelves
                            val shelvesChanged = cleanedShelves != existingShelves || existingShelves.isEmpty()
                            val activeMoodFilter = if (forceBypassCooldown) null else _homeExploreState.value.selectedHomeMoodParams
                            val displayShelves = if (activeMoodFilter == null) {
                                if (shelvesChanged) cleanedShelves else existingShelves
                            } else {
                                existingShelves
                            }
                            val firstTracks = cleanedShelves.firstOrNull { it.tracks.isNotEmpty() }?.tracks.orEmpty()
                            if (shelvesChanged || existingShelves.isEmpty()) {
                                onEnsureActiveTrackFromHome(firstTracks)
                            }
                            _homeExploreState.update {
                                it.copy(
                                    loading = false,
                                    refreshing = false,
                                    shelves = displayShelves,
                                    selectedHomeMoodParams = activeMoodFilter,
                                    tracks = if (it.tracks.isEmpty()) firstTracks else it.tracks,
                                )
                            }
                            saveSwrSnapshot(signedIn)
                            if (shelvesChanged || existingShelves.isEmpty()) {
                                onHomeDisplayShelvesUpdated(displayShelves)
                                statusEmitter(stringsProvider().personalizedShelvesCount(displayShelves.size))
                                onScheduleWarmupAndPrefetch(displayShelves)
                            }
                        }
                        .onFailure { err ->
                            handleRateLimitIfNeeded(err)
                            val hadEmpty = _homeExploreState.value.shelves.isEmpty()
                            _homeExploreState.update { it.copy(loading = false, refreshing = false) }
                            if (hadEmpty) {
                                statusEmitter(stringsProvider().homeErrorStatus(err.message.orEmpty()))
                            }
                        }
                }

                // Secondary Explore & Home Mood Chips run independently without blocking Home.
                if (!skipExploreNetwork) {
                    launch {
                        delay(120L)
                        runSuspendCatching { exploreCoalescer.getOrAwait(exploreCacheKey) { engine.fetchExploreFeed() } }
                            .onSuccess { explore ->
                                val cleanedExplore = filterDislikedFromShelves(
                                    SonataViewModel.normalizeAndMergeHomeShelves(explore.shelves),
                                    dislikedTrackIdsProvider(),
                                )
                                val exploreChanged = pageStore?.put(
                                    exploreCacheKey,
                                    PageCacheKind.EXPLORE,
                                    requestProviderKey,
                                    PageCacheCodecs.encodeShelvesSnapshot(ShelvesCacheSnapshot(cleanedExplore)),
                                )?.changed ?: true
                                if (exploreChanged || _homeExploreState.value.exploreShelves.isEmpty() || _homeExploreState.value.moodCategories != explore.moods) {
                                    _homeExploreState.update { state ->
                                        state.copy(
                                            exploreShelves = if (exploreChanged || state.exploreShelves.isEmpty()) cleanedExplore else state.exploreShelves,
                                            moodCategories = explore.moods,
                                        )
                                    }
                                }
                                saveSwrSnapshot(signedIn)
                            }
                            .onFailure { err ->
                                handleRateLimitIfNeeded(err)
                                Log.w("SonataExplore", "Explore feed fetch failed: ${err.message}")
                            }
                    }
                }
                if (!skipHomeNetwork || _homeExploreState.value.homeMoodChips.isEmpty()) {
                    launch {
                        delay(180L)
                        runSuspendCatching { engine.fetchHomeMoodChips() }
                            .onSuccess { chips ->
                                if (chips.isNotEmpty()) {
                                    _homeExploreState.update { state ->
                                        if (state.homeMoodChips == chips) state else state.copy(homeMoodChips = chips)
                                    }
                                    saveSwrSnapshot(signedIn)
                                }
                            }
                            .onFailure { err ->
                                handleRateLimitIfNeeded(err)
                                Log.w("SonataExplore", "Home mood chips fetch failed: ${err.message}")
                            }
                    }
                }

                if (signedIn) {
                    launch {
                        runSuspendCatching { engine.getAccountProfile() }
                            .onSuccess { profile ->
                                if (activeProviderKeyProvider() == requestProviderKey) {
                                    onHomeProfileFetched(profile)
                                }
                            }
                            .onFailure { err -> Log.w("SonataLibrary", "Profile fetch failed: ${err.message}") }
                    }
                    launch {
                        var playlists = runSuspendCatching { engine.fetchLibraryPlaylists() }
                            .onFailure { err ->
                                handleRateLimitIfNeeded(err)
                                Log.w("SonataLibrary", "Library playlists fetch failed: ${err.message}")
                            }
                            .getOrNull()
                        if ((playlists == null || playlists.size <= 1) && SystemClock.elapsedRealtime() >= rateLimitBackoffUntilMs) {
                            delay(600L)
                            playlists = runSuspendCatching { engine.fetchLibraryPlaylists() }
                                .onFailure { err ->
                                    handleRateLimitIfNeeded(err)
                                    Log.w("SonataLibrary", "Library playlists retry failed: ${err.message}")
                                }
                                .getOrNull() ?: playlists
                        }
                        if (activeProviderKeyProvider() == requestProviderKey) {
                            onHomeLibraryPlaylistsFetched(playlists)
                        }
                    }
                    launch {
                        delay(200L)
                        runSuspendCatching { engine.fetchListeningHistory() }
                            .onSuccess { history ->
                                if (activeProviderKeyProvider() == requestProviderKey) {
                                    onHomeHistoryFetched(history)
                                }
                            }
                            .onFailure { err ->
                                handleRateLimitIfNeeded(err)
                                Log.w("SonataLibrary", "Listening history fetch failed: ${err.message}")
                            }
                    }
                    launch {
                        delay(250L)
                        val likedCollectionId = likedCollectionIdForProvider(requestProviderKey)
                        runSuspendCatching { engine.fetchCollectionTracks(likedCollectionId) }
                            .onSuccess { likedTracks ->
                                if (activeProviderKeyProvider() == requestProviderKey) {
                                    onHomeLikedTracksFetched(likedTracks)
                                }
                            }
                            .onFailure { err ->
                                handleRateLimitIfNeeded(err)
                                Log.w("SonataLibrary", "Liked music cover fetch failed: ${err.message}")
                            }
                    }
                    launch {
                        delay(300L)
                        val (savedAlbums, followedArtists) = coroutineScope {
                            val albumsDeferred = async {
                                runSuspendCatching { engine.fetchSavedAlbums() }
                                    .onFailure { err ->
                                        handleRateLimitIfNeeded(err)
                                        Log.w("SonataLibrary", "Saved albums fetch failed: ${err.message}")
                                    }
                                    .getOrDefault(emptyList())
                            }
                            val artistsDeferred = async {
                                runSuspendCatching { engine.fetchFollowedArtists() }
                                    .onFailure { err ->
                                        handleRateLimitIfNeeded(err)
                                        Log.w("SonataLibrary", "Followed artists fetch failed: ${err.message}")
                                    }
                                    .getOrDefault(emptyList())
                            }
                            albumsDeferred.await() to artistsDeferred.await()
                        }
                        if (activeProviderKeyProvider() == requestProviderKey) {
                            onHomeSavedAlbumsAndArtistsFetched(savedAlbums, followedArtists)
                        }
                    }
                } else {
                    if (activeProviderKeyProvider() == requestProviderKey) {
                        onHomeLibraryPlaylistsFetched(null)
                        onHomeSavedAlbumsAndArtistsFetched(emptyList(), emptyList())
                    }
                }

                homeJob?.join()
            } finally {
                if (homeFetchSequence.get() == fetchSeq) {
                    homeFetchInFlight = false
                }
            }
        }
    }

    override fun refreshRadioRateLimited(forceManual: Boolean) {
        if (preferences.state.value.personalOnlyMode) {
            radioFetchInFlight = false
            return
        }
        val providerKey = activeProviderKeyProvider()
        val mixCacheKey = PageCacheStore.buildKey(
            provider = providerKey,
            signedIn = signedInHintProvider(),
            langCode = currentLangCode(),
            kind = PageCacheKind.MIX,
        )
        val pageStore = HomeFeedSwrCache.storeOrNull()
        val cachedMixEntry = pageStore?.get(mixCacheKey, PageCacheKind.MIX)
        val cachedMixSnap = cachedMixEntry?.let { entry ->
            PageCacheCodecs.decodeShelvesSnapshot(entry.payload)
        }?.takeIf { it.shelves.isNotEmpty() }
        if (cachedMixSnap != null && _homeExploreState.value.radioMixShelves.isEmpty()) {
            _homeExploreState.update { state ->
                if (state.radioMixShelves.isNotEmpty()) state else state.copy(radioMixShelves = cachedMixSnap.shelves)
            }
        }
        if (!forceManual && cachedMixEntry?.freshness == CacheFreshness.FRESH && cachedMixSnap != null) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now < rateLimitBackoffUntilMs || radioFetchInFlight) return
        val cooldown = if (forceManual) MANUAL_REFRESH_COOLDOWN_MS else AUTO_REFRESH_COOLDOWN_MS
        if (_homeExploreState.value.radioMixShelves.isNotEmpty() && now - lastRadioFetchAtMs < cooldown) {
            return
        }
        radioFetchInFlight = true
        radioRefreshJob?.cancel()
        radioRefreshJob = scope.launch(ioDispatcher) {
            try {
                val engine = catalogAuthProvider() ?: return@launch
                lastRadioFetchAtMs = SystemClock.elapsedRealtime()
                runSuspendCatching { mixCoalescer.getOrAwait(mixCacheKey) { engine.fetchRadioMixes() } }
                    .onSuccess { rawMixes ->
                        lastRadioFetchAtMs = SystemClock.elapsedRealtime()
                        val mixes = SonataViewModel.normalizeRadioMixShelves(rawMixes)
                        val existingMixes = _homeExploreState.value.radioMixShelves
                        val mixChanged = if (mixes.isNotEmpty()) {
                            pageStore?.put(
                                mixCacheKey,
                                PageCacheKind.MIX,
                                providerKey,
                                PageCacheCodecs.encodeShelvesSnapshot(ShelvesCacheSnapshot(mixes)),
                            )?.changed ?: true
                        } else {
                            false
                        }
                        if ((mixChanged || existingMixes.isEmpty()) &&
                            (mixes.isNotEmpty() || existingMixes.isEmpty()) &&
                            mixes != existingMixes
                        ) {
                            _homeExploreState.update { it.copy(radioMixShelves = mixes) }
                        }
                    }
                    .onFailure { err ->
                        handleRateLimitIfNeeded(err)
                        Log.w("SonataRadio", "Radio mixes fetch failed: ${err.message}")
                    }
            } finally {
                radioFetchInFlight = false
            }
        }
    }

    fun selectHomeMoodChip(params: String?) {
        if (preferences.state.value.personalOnlyMode) return
        val currentSelected = _homeExploreState.value.selectedHomeMoodParams
        val nextParams = when {
            params.isNullOrBlank() -> null
            currentSelected == params -> null
            else -> params
        }
        homeMoodChipJob?.cancel()
        if (nextParams == null) {
            val cachedFull = fullHomeShelves
            if (cachedFull.isNotEmpty()) {
                _homeExploreState.update {
                    it.copy(
                        selectedHomeMoodParams = null,
                        shelves = cachedFull,
                        refreshing = false,
                    )
                }
                onHomeDisplayShelvesUpdated(cachedFull)
                statusEmitter(stringsProvider().personalizedShelvesCount(cachedFull.size))
                return
            }
            _homeExploreState.update { it.copy(selectedHomeMoodParams = null, refreshing = true) }
            homeMoodChipJob = scope.launch(ioDispatcher) {
                val engine = catalogAuthProvider() ?: run {
                    _homeExploreState.update { it.copy(refreshing = false) }
                    statusEmitter(engineUnavailableMessage())
                    return@launch
                }
                runSuspendCatching { engine.fetchHomeMoodFeed(null) }
                    .onSuccess { rawShelves ->
                        if (!isActive || _homeExploreState.value.selectedHomeMoodParams != null) return@onSuccess
                        val cleaned = SonataViewModel.normalizeAndMergeHomeShelves(rawShelves)
                        if (cleaned.isNotEmpty()) {
                            fullHomeShelves = cleaned
                        }
                        _homeExploreState.update { state ->
                            state.copy(
                                shelves = cleaned.ifEmpty { state.shelves },
                                refreshing = false,
                            )
                        }
                        onHomeDisplayShelvesUpdated(cleaned)
                        statusEmitter(stringsProvider().personalizedShelvesCount(cleaned.size))
                    }
                    .onFailure { err ->
                        handleRateLimitIfNeeded(err)
                        _homeExploreState.update { it.copy(refreshing = false) }
                        statusEmitter(stringsProvider().homeErrorStatus(err.message.orEmpty()))
                    }
            }
            return
        }

        _homeExploreState.update { it.copy(selectedHomeMoodParams = nextParams, refreshing = true) }
        homeMoodChipJob = scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: run {
                _homeExploreState.update { it.copy(selectedHomeMoodParams = null, refreshing = false) }
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            runSuspendCatching { engine.fetchHomeMoodFeed(nextParams) }
                .onSuccess { rawShelves ->
                    if (!isActive || _homeExploreState.value.selectedHomeMoodParams != nextParams) return@onSuccess
                    val cleaned = SonataViewModel.normalizeAndMergeHomeShelves(rawShelves)
                    _homeExploreState.update { state ->
                        state.copy(
                            shelves = cleaned.ifEmpty { state.shelves },
                            refreshing = false,
                        )
                    }
                    onHomeDisplayShelvesUpdated(cleaned)
                    statusEmitter(stringsProvider().personalizedShelvesCount(cleaned.size))
                }
                .onFailure { err ->
                    handleRateLimitIfNeeded(err)
                    _homeExploreState.update { state ->
                        val fallback = if (fullHomeShelves.isNotEmpty()) fullHomeShelves else state.shelves
                        state.copy(
                            selectedHomeMoodParams = null,
                            shelves = fallback,
                            refreshing = false,
                        )
                    }
                    statusEmitter(stringsProvider().homeErrorStatus(err.message.orEmpty()))
                }
        }
    }

    override fun openMoodCategory(title: String, browseId: String, params: String) {
        if (preferences.state.value.personalOnlyMode) return
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank() && browseId.isBlank()) return
        onCancelPrefetch()
        moodCategoryJob?.cancel()
        val s = stringsProvider()
        val displayTitle = localizeMoodTitle(cleanTitle, s).ifBlank { cleanTitle }
        onPrepareMoodNavigation()
        _homeExploreState.update {
            it.copy(
                moodCategoryTitle = displayTitle,
                moodCategoryShelves = emptyList(),
                moodCategoryLoading = true,
            )
        }
        statusEmitter(s.loadingNamedStatus(displayTitle))
        moodCategoryJob = scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: run {
                _homeExploreState.update { it.copy(moodCategoryLoading = false) }
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            var resolvedBrowseId = browseId.trim()
            var resolvedParams = params.trim()

            if (resolvedBrowseId.isBlank() || resolvedParams.isBlank()) {
                var categories = _homeExploreState.value.moodCategories
                if (categories.isEmpty()) {
                    runSuspendCatching { engine.fetchExploreFeed() }
                        .onSuccess { feed ->
                            categories = feed.moods
                            val cleanedExplore = SonataViewModel.normalizeAndMergeHomeShelves(feed.shelves)
                            _homeExploreState.update { state ->
                                state.copy(
                                    exploreShelves = cleanedExplore.ifEmpty { state.exploreShelves },
                                    moodCategories = feed.moods.ifEmpty { state.moodCategories },
                                )
                            }
                        }
                        .onFailure { handleRateLimitIfNeeded(it) }
                }
                val match = categories.firstOrNull { cat ->
                    val catRaw = cat.title.trim()
                    val catLoc = localizeMoodTitle(catRaw, s)
                    val enLoc = localizeMoodTitle(catRaw, EnglishSonataStrings)
                    catRaw.equals(cleanTitle, ignoreCase = true) ||
                        catRaw.equals(displayTitle, ignoreCase = true) ||
                        catLoc.equals(cleanTitle, ignoreCase = true) ||
                        catLoc.equals(displayTitle, ignoreCase = true) ||
                        enLoc.equals(cleanTitle, ignoreCase = true) ||
                        (resolvedBrowseId.isNotBlank() && cat.browseId == resolvedBrowseId)
                }
                if (match != null) {
                    if (resolvedBrowseId.isBlank()) resolvedBrowseId = match.browseId
                    if (resolvedParams.isBlank()) resolvedParams = match.params
                }
            }

            if (resolvedBrowseId.isNotBlank()) {
                val providerKey = activeProviderKeyProvider()
                val moodCacheKey = PageCacheStore.buildKey(
                    provider = providerKey,
                    signedIn = signedInHintProvider(),
                    langCode = currentLangCode(),
                    kind = PageCacheKind.MOOD_CATEGORY,
                    id = "$resolvedBrowseId|$resolvedParams",
                )
                val pageStore = HomeFeedSwrCache.storeOrNull()
                val cachedMoodEntry = pageStore?.get(moodCacheKey, PageCacheKind.MOOD_CATEGORY)
                val cachedMoodShelves = cachedMoodEntry
                    ?.let { entry -> PageCacheCodecs.decodeShelvesSnapshot(entry.payload)?.shelves }
                    ?.takeIf { it.isNotEmpty() }
                val renderedFromCache = cachedMoodShelves != null
                if (cachedMoodShelves != null) {
                    _homeExploreState.update {
                        it.copy(
                            moodCategoryTitle = displayTitle,
                            moodCategoryShelves = cachedMoodShelves,
                            moodCategoryLoading = false,
                        )
                    }
                    statusEmitter(displayTitle)
                    if (cachedMoodEntry?.freshness == CacheFreshness.FRESH) {
                        return@launch
                    }
                }
                val rawShelves = runSuspendCatching {
                    moodCategoryCoalescer.getOrAwait(moodCacheKey) {
                        engine.fetchMoodCategory(resolvedBrowseId, resolvedParams)
                    }
                }.onFailure { err ->
                    handleRateLimitIfNeeded(err)
                }.getOrDefault(emptyList())
                if (!isActive) return@launch
                val cleaned = SonataViewModel.normalizeAndMergeHomeShelves(rawShelves)
                if (cleaned.isNotEmpty()) {
                    val moodChanged = pageStore?.put(
                        moodCacheKey,
                        PageCacheKind.MOOD_CATEGORY,
                        providerKey,
                        PageCacheCodecs.encodeShelvesSnapshot(ShelvesCacheSnapshot(cleaned)),
                    )?.changed ?: true
                    if (!renderedFromCache || moodChanged) {
                        _homeExploreState.update {
                            it.copy(
                                moodCategoryTitle = displayTitle,
                                moodCategoryShelves = cleaned,
                                moodCategoryLoading = false,
                            )
                        }
                        statusEmitter(displayTitle)
                    }
                    return@launch
                } else if (renderedFromCache) {
                    return@launch
                }
            }

            if (!isActive) return@launch
            _homeExploreState.update {
                it.copy(
                    moodCategoryTitle = null,
                    moodCategoryShelves = emptyList(),
                    moodCategoryLoading = false,
                )
            }
            search("$cleanTitle music")
        }
    }

    fun closeMoodCategory() {
        moodCategoryJob?.cancel()
        _homeExploreState.update {
            it.copy(
                moodCategoryTitle = null,
                moodCategoryShelves = emptyList(),
                moodCategoryLoading = false,
            )
        }
    }

    override fun clearMoodStateForOverlay() {
        _homeExploreState.update {
            it.copy(
                moodCategoryTitle = null,
                moodCategoryShelves = emptyList(),
                moodCategoryLoading = false,
            )
        }
    }

    override fun filterDislikedShelves(dislikedIds: Set<String>) {
        _homeExploreState.update { state ->
            state.copy(
                shelves = filterDislikedFromShelves(state.shelves, dislikedIds),
                exploreShelves = filterDislikedFromShelves(state.exploreShelves, dislikedIds),
            )
        }
    }

    override fun hydrateFromSwrCacheIfEmpty() {
        if (preferences.state.value.personalOnlyMode) return
        if (_homeExploreState.value.shelves.isNotEmpty()) return
        val dir = env.cacheDirProvider?.invoke() ?: return
        val snap = HomeFeedSwrCache.loadHomeExploreSwr(
            cacheDir = dir,
            signedIn = signedInHintProvider(),
            langCode = languageCodeProvider(),
            providerKey = activeProviderKeyProvider(),
        ) ?: return
        val disliked = dislikedTrackIdsProvider()
        val shelves = filterDislikedFromShelves(snap.shelves, disliked)
        val explore = filterDislikedFromShelves(snap.exploreShelves, disliked)
        if (shelves.isEmpty() && explore.isEmpty()) return
        fullHomeShelves = shelves
        val firstTracks = shelves.firstOrNull { it.tracks.isNotEmpty() }?.tracks.orEmpty()
        _homeExploreState.update { state ->
            if (state.shelves.isNotEmpty()) {
                state
            } else {
                state.copy(
                    loading = false,
                    shelves = shelves,
                    exploreShelves = if (state.exploreShelves.isEmpty()) explore else state.exploreShelves,
                    moodCategories = if (state.moodCategories.isEmpty()) snap.moodCategories else state.moodCategories,
                    homeMoodChips = if (state.homeMoodChips.isEmpty()) snap.homeMoodChips else state.homeMoodChips,
                    tracks = if (state.tracks.isEmpty()) firstTracks else state.tracks,
                )
            }
        }
        if (shelves.isNotEmpty()) {
            onHomeDisplayShelvesUpdated(shelves)
        }
    }

    private fun saveSwrSnapshot(signedIn: Boolean) {
        val dir = env.cacheDirProvider?.invoke() ?: return
        val st = _homeExploreState.value
        val shelvesToSave = fullHomeShelves.ifEmpty { st.shelves }
        HomeFeedSwrCache.saveHomeExploreSwr(
            cacheDir = dir,
            signedIn = signedIn,
            langCode = languageCodeProvider(),
            shelves = shelvesToSave,
            exploreShelves = st.exploreShelves,
            moodCategories = st.moodCategories,
            homeMoodChips = st.homeMoodChips,
            providerKey = activeProviderKeyProvider(),
        )
    }

    override fun clearSwrCaches() {
        HomeFeedSwrCache.clearHomeExploreSwr(env.cacheDirProvider?.invoke())
        HomeFeedSwrCache.storeOrNull()?.let { store ->
            store.invalidateKind(PageCacheKind.HOME)
            store.invalidateKind(PageCacheKind.EXPLORE)
            store.invalidateKind(PageCacheKind.MIX)
            store.invalidateKind(PageCacheKind.MOOD_CATEGORY)
            store.invalidateKind(PageCacheKind.SEARCH)
        }
    }

    override fun invalidateFeedCooldowns() {
        lastHomeExploreFetchAtMs = 0L
        lastRadioFetchAtMs = 0L
    }

    override fun markHomeLoadingStopped() {
        _homeExploreState.update { it.copy(loading = false) }
    }

    internal fun setHomeExploreStateForTesting(state: HomeExploreUiState) {
        _homeExploreState.value = state
    }

    override fun resetOnAuthChange() {
        onQueryChange("")
        clearSwrCaches()
        refreshJob?.cancel()
        radioRefreshJob?.cancel()
        homeFetchInFlight = false
        radioFetchInFlight = false
        fullHomeShelves = emptyList()
        lastHomeExploreFetchAtMs = 0L
        lastRadioFetchAtMs = 0L
        _homeExploreState.update {
            it.copy(
                shelves = emptyList(),
                exploreShelves = emptyList(),
                radioMixShelves = emptyList(),
                selectedHomeMoodParams = null,
                homeMoodChips = emptyList(),
                moodCategoryTitle = null,
                moodCategoryShelves = emptyList(),
                moodCategoryLoading = false,
            )
        }
    }

    override fun cancelJobsOnPersonalOnly() {
        clearSwrCaches()
        refreshJob?.cancel()
        radioRefreshJob?.cancel()
        homeMoodChipJob?.cancel()
        moodCategoryJob?.cancel()
        onQueryChange("")
        homeFetchInFlight = false
        radioFetchInFlight = false
        _homeExploreState.update {
            it.copy(
                loading = false,
                refreshing = false,
                shelves = emptyList(),
                exploreShelves = emptyList(),
                moodCategories = emptyList(),
                homeMoodChips = emptyList(),
                selectedHomeMoodParams = null,
                radioMixShelves = emptyList(),
                tracks = emptyList(),
                moodCategoryTitle = null,
                moodCategoryShelves = emptyList(),
                moodCategoryLoading = false,
            )
        }
    }

    private suspend fun queryEnabledMetadataExtensions(
        engine: ExtensionsGateway,
        query: String,
    ): List<AndroidTrack> {
        val snapshot = runSuspendCatching { engine.extensionsSnapshot() }.getOrNull() ?: return emptyList()
        val enabledIds = snapshot.installed
            .filter { it.enabled && it.roles.metadata && it.id.isNotBlank() }
            .map { it.id }
        if (enabledIds.isEmpty()) return emptyList()
        return coroutineScope {
            enabledIds.take(4).map { extId ->
                async {
                    runSuspendCatching { engine.extensionsSearch(extId, query, null, 10u) }
                        .getOrNull()
                        .orEmpty()
                }
            }.flatMap { it.await() }
        }
    }

    fun onCleared() {
        refreshJob?.cancel()
        refreshJob = null
        radioRefreshJob?.cancel()
        radioRefreshJob = null
        homeMoodChipJob?.cancel()
        homeMoodChipJob = null
        moodCategoryJob?.cancel()
        moodCategoryJob = null
        searchDebounceJob?.cancel()
        searchDebounceJob = null
        searchJob?.cancel()
        searchJob = null
    }

    companion object {
        private const val AUTO_REFRESH_COOLDOWN_MS = 18_000L
        private const val MANUAL_REFRESH_COOLDOWN_MS = 4_000L
        private const val RATE_LIMIT_BACKOFF_MS = 45_000L
    }
}
