/*
 * Domain controller owning Home/Explore/Radio feed loading with rate-limit backoff,
 * mood chips & category browsing, and multi-source debounced Search (SearchUiState + HomeExploreUiState).
 */
package dev.sonata.android.viewmodel

import android.os.SystemClock
import android.util.Log
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.HomeFeedSwrCache
import dev.sonata.android.data.LocalAudioTrack
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.SonataEngineGateway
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
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSearchResult
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

internal class SearchAndExploreController(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val preferences: SonataPreferences,
    private val engineProvider: suspend () -> SonataEngineGateway?,
    private val engineUnavailableMessage: () -> String,
    private val ensureEngineBootstrapIfFailed: () -> Unit,
    private val engineInitFailedProvider: () -> Boolean,
    private val stringsProvider: () -> SonataStrings,
    private val statusEmitter: (String) -> Unit,
    private val serversProvider: () -> List<AndroidServerProfile>,
    private val localTracksProvider: () -> List<LocalAudioTrack>,
    private val downloadedTracksProvider: () -> List<AndroidTrack>,
    private val dislikedTrackIdsProvider: () -> Set<String>,
    private val lastPlayedProvider: () -> List<AndroidTrack>,
    private val onHomeProfileFetched: (uniffi.sonata_android.AndroidAccountProfile?) -> Unit,
    private val onHomeLibraryPlaylistsFetched: (List<AndroidPlaylist>?) -> Unit,
    private val onHomeLikedTracksFetched: (List<AndroidTrack>) -> Unit,
    private val onHomeHistoryFetched: (List<AndroidTrack>) -> Unit,
    private val onHomeSavedAlbumsAndArtistsFetched: (List<AndroidHomeCard>, List<AndroidHomeCard>) -> Unit = { _, _ -> },
    private val onHomeDisplayShelvesUpdated: (List<AndroidHomeShelf>) -> Unit,
    private val onPersonalOnlyFeedCleared: () -> Unit,
    private val onEnsureActiveTrackFromHome: (shelves: List<AndroidHomeShelf>, firstTracks: List<AndroidTrack>) -> Unit,
    private val onScheduleWarmupAndPrefetch: (List<AndroidHomeShelf>) -> Unit,
    private val onPrefetchSearchResults: (List<AndroidTrack>) -> Unit,
    private val onCancelPrefetch: () -> Unit,
    private val onPrepareSearchNavigation: () -> Unit,
    private val onPrepareMoodNavigation: () -> Unit,
    private val onScanLocalMusic: () -> Unit,
    private val cacheDirProvider: (() -> File)? = null,
    private val signedInHintProvider: () -> Boolean = { false },
    private val signedInHintRecorder: (Boolean) -> Unit = {},
    private val languageCodeProvider: () -> String = { "en" },
    private val activeProviderKeyProvider: () -> String = { "ytm" },
    private val onExtensionVerificationRequired: (String, String) -> Unit = { _, _ -> },
) {
    internal val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    internal val _homeExploreState = MutableStateFlow(HomeExploreUiState())
    val homeExploreState: StateFlow<HomeExploreUiState> = _homeExploreState.asStateFlow()

    @Volatile internal var lastHomeExploreFetchAtMs: Long = 0L
    @Volatile internal var lastRadioFetchAtMs: Long = 0L
    @Volatile private var rateLimitBackoffUntilMs: Long = 0L
    @Volatile internal var homeFetchInFlight: Boolean = false
    @Volatile internal var radioFetchInFlight: Boolean = false
    @Volatile internal var fullHomeShelves: List<AndroidHomeShelf> = emptyList()
    private val homeFetchSequence = AtomicLong(0L)

    internal var refreshJob: Job? = null
    internal var radioRefreshJob: Job? = null
    internal var homeMoodChipJob: Job? = null
    internal var moodCategoryJob: Job? = null
    private var searchDebounceJob: Job? = null
    internal var searchJob: Job? = null

    fun handleRateLimitIfNeeded(err: Throwable) {
        val backoffMs = RateLimitPolicy.backoffMsFor(err, RATE_LIMIT_BACKOFF_MS) ?: return
        rateLimitBackoffUntilMs = SystemClock.elapsedRealtime() + backoffMs
        Log.w(
            "SonataRateLimit",
            "Typed RateLimited received; backing off feed requests for ${backoffMs / 1000}s",
        )
    }

    fun onQueryChange(newQuery: String) {
        _searchState.update { it.copy(query = newQuery) }
    }

    fun searchDebounced(newQuery: String) {
        _searchState.update { it.copy(query = newQuery) }
        searchDebounceJob?.cancel()
        val trimmed = newQuery.trim()
        if (trimmed.length < 2) {
            searchJob?.cancel()
            _searchState.update { it.copy(loading = false, serverSearchLoading = false) }
            return
        }
        searchDebounceJob = scope.launch(mainDispatcher) {
            delay(320L)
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
            val engine = engineProvider() ?: return@launch
            val raw = runSuspendCatching { engine.extensionsSnapshotJson() }.getOrNull() ?: return@launch
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@launch
            val installed = root.optJSONArray("installed") ?: return@launch
            val providers = buildList {
                for (i in 0 until installed.length()) {
                    val obj = installed.optJSONObject(i) ?: continue
                    val enabled = obj.optBoolean("enabled", false)
                    val roles = obj.optJSONObject("roles")
                    if (enabled && roles?.optBoolean("metadata", false) == true) {
                        val id = obj.optString("id").trim()
                        val manifest = obj.optJSONObject("manifest")
                        val displayName = manifest?.optString("displayName").orEmpty().ifBlank { id }
                        if (id.isNotBlank()) {
                            add(SearchExtensionProvider(id = id, displayName = displayName))
                        }
                    }
                }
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
        _searchState.update { it.copy(selectedExtensionProviderId = normalized) }
        if (current.query.trim().length >= 2) {
            search(overrideQuery = current.query)
        }
    }

    fun search(overrideQuery: String? = null) {
        val q = (overrideQuery ?: _searchState.value.query).trim()
        if (q.isEmpty()) return
        onCancelPrefetch()
        searchJob?.cancel()
        searchJob = scope.launch(ioDispatcher) {
            val engine = engineProvider() ?: run {
                val msg = engineUnavailableMessage()
                _searchState.update { it.copy(loading = false, serverSearchLoading = false) }
                statusEmitter(msg)
                return@launch
            }
            val s = stringsProvider()
            val currentSettings = preferences.state.value
            val personalOnly = currentSettings.personalOnlyMode
            val includeJioSaavn = currentSettings.effectiveJioSaavnEnabled()
            val hasEnabledServers = serversProvider().any { it.enabled }
            onPrepareSearchNavigation()
            val selectedExtAtStart = _searchState.value.selectedExtensionProviderId
            _searchState.update { state ->
                val updatedHistory = (listOf(q) + state.recentSearches.filterNot { it.equals(q, ignoreCase = true) }).take(12)
                state.copy(
                    query = if (overrideQuery != null) q else state.query,
                    recentSearches = updatedHistory,
                    loading = !personalOnly || !selectedExtAtStart.isNullOrBlank(),
                    serverSearchLoading = hasEnabledServers && selectedExtAtStart.isNullOrBlank(),
                    serverSearchResult = if (hasEnabledServers) state.serverSearchResult else null,
                    extensionSearchError = null,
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

            val selectedExtId = _searchState.value.selectedExtensionProviderId
            if (!selectedExtId.isNullOrBlank()) {
                val providerLabel = _searchState.value.availableExtensionProviders
                    .firstOrNull { it.id == selectedExtId }
                    ?.displayName
                    ?: selectedExtId
                var extError: Throwable? = null
                val extTracks = withTimeoutOrNull(45_000L) {
                    runSuspendCatching { engine.extensionsSearch(selectedExtId, q, "track", 30u) }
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
                    val pendingRaw = runSuspendCatching { engine.extensionsPendingVerificationJson(selectedExtId) }.getOrNull()
                    val pendingObj = pendingRaw?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val authUrl = pendingObj?.optString("authUrl").orEmpty()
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
                            runSuspendCatching { engine.extensionsSearch(targetExtId, extQuery, null, 25u) }.getOrNull()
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
                val srvResult = queryAllServers(engine, q, hasEnabledServers)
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

            val serverJob = if (hasEnabledServers) {
                launch {
                    val srvResult = queryAllServers(engine, q, true)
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
            val (ytResult, jioTracks, extTracks) = coroutineScope {
                val ytDeferred = async { runSuspendCatching { engine.searchSongs(q) } }
                val jioDeferred = if (includeJioSaavn) {
                    async {
                        withTimeoutOrNull(4_000L) {
                            runSuspendCatching { engine.searchJiosaavn(q, 6u) }.getOrNull()
                        }.orEmpty()
                    }
                } else {
                    null
                }
                val extDeferred = async {
                    withTimeoutOrNull(5_000L) {
                        queryEnabledMetadataExtensions(engine, q)
                    }.orEmpty()
                }
                Triple(
                    ytDeferred.await(),
                    jioDeferred?.await().orEmpty(),
                    extDeferred.await(),
                )
            }
            if (!isActive) {
                serverJob?.cancel()
                return@launch
            }
            ytResult
                .onSuccess { ytTracks ->
                    val merged = if (jioTracks.isEmpty() && extTracks.isEmpty()) {
                        (ytTracks + offlinePool).distinctBy { it.id }
                    } else {
                        val seenKeys = ytTracks.mapTo(HashSet()) {
                            "${it.title.trim().lowercase()}|${it.artist.trim().lowercase()}"
                        }
                        val extraExt = extTracks.filter { ext ->
                            seenKeys.add("${ext.title.trim().lowercase()}|${ext.artist.trim().lowercase()}")
                        }
                        val extraJio = jioTracks.filter { js ->
                            seenKeys.add("${js.title.trim().lowercase()}|${js.artist.trim().lowercase()}")
                        }
                        (extraExt + ytTracks + extraJio + offlinePool).distinctBy { it.id }
                    }
                    _searchState.update { state ->
                        if (state.query.trim() != q) return@update state
                        state.copy(
                            loading = false,
                            tracks = merged,
                            listTitle = s.searchResultsHeader(q),
                        )
                    }
                    if (_searchState.value.query.trim() == q) {
                        val statusText = if (includeJioSaavn && jioTracks.isNotEmpty()) {
                            s.songsFoundYtmJioCount(merged.size)
                        } else {
                            s.songsFoundCount(merged.size)
                        }
                        statusEmitter(statusText)
                        onPrefetchSearchResults(ytTracks.take(2))
                    }
                }
                .onFailure { err ->
                    val fallback = (jioTracks + offlinePool).distinctBy { it.id }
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
                            statusEmitter(s.songsFoundJioCount(fallback.size))
                        }
                    } else {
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
        engine: SonataEngineGateway,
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

    fun loadHome(forceRefresh: Boolean = false) {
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

    fun refreshHomeAndExploreRateLimited(
        forceManual: Boolean = false,
        showBlockingSpinner: Boolean = false,
        forceBypassCooldown: Boolean = false,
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
                val engine = engineProvider() ?: run {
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
                signedInHintRecorder(signedIn)

                // Launch Home FIRST so Explore / playlists / history never contend with critical Home paint.
                val homeJob = launch {
                    runSuspendCatching { engine.fetchHomeFeed() }
                        .onSuccess { rawShelves ->
                            lastHomeExploreFetchAtMs = SystemClock.elapsedRealtime()
                            val cleanedShelves = filterDislikedFromShelves(
                                SonataViewModel.normalizeAndMergeHomeShelves(rawShelves),
                                dislikedTrackIdsProvider(),
                            )
                            fullHomeShelves = cleanedShelves
                            val existingShelves = _homeExploreState.value.shelves
                            val shelves = if (cleanedShelves == existingShelves) existingShelves else cleanedShelves
                            val activeMoodFilter = if (forceBypassCooldown) null else _homeExploreState.value.selectedHomeMoodParams
                            val displayShelves = if (activeMoodFilter == null) shelves else existingShelves
                            val firstTracks = shelves.firstOrNull { it.tracks.isNotEmpty() }?.tracks.orEmpty()
                            onEnsureActiveTrackFromHome(displayShelves, firstTracks)
                            _homeExploreState.update {
                                it.copy(
                                    loading = false,
                                    refreshing = false,
                                    shelves = displayShelves,
                                    selectedHomeMoodParams = activeMoodFilter,
                                    tracks = if (it.tracks.isEmpty()) firstTracks else it.tracks,
                                )
                            }
                            onHomeDisplayShelvesUpdated(displayShelves)
                            statusEmitter(stringsProvider().personalizedShelvesCount(displayShelves.size))
                            saveSwrSnapshot(signedIn)
                            onScheduleWarmupAndPrefetch(displayShelves)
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
                launch {
                    delay(120L)
                    runSuspendCatching { engine.fetchExploreFeed() }
                        .onSuccess { explore ->
                            val cleanedExplore = filterDislikedFromShelves(
                                SonataViewModel.normalizeAndMergeHomeShelves(explore.shelves),
                                dislikedTrackIdsProvider(),
                            )
                            _homeExploreState.update { state ->
                                state.copy(
                                    exploreShelves = cleanedExplore,
                                    moodCategories = explore.moods,
                                )
                            }
                            saveSwrSnapshot(signedIn)
                        }
                        .onFailure { err ->
                            handleRateLimitIfNeeded(err)
                            Log.w("SonataExplore", "Explore feed fetch failed: ${err.message}")
                        }
                }
                launch {
                    delay(180L)
                    runSuspendCatching { engine.fetchHomeMoodChips() }
                        .onSuccess { chips ->
                            if (chips.isNotEmpty()) {
                                _homeExploreState.update { state -> state.copy(homeMoodChips = chips) }
                                saveSwrSnapshot(signedIn)
                            }
                        }
                        .onFailure { err ->
                            handleRateLimitIfNeeded(err)
                            Log.w("SonataExplore", "Home mood chips fetch failed: ${err.message}")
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

                homeJob.join()
            } finally {
                if (homeFetchSequence.get() == fetchSeq) {
                    homeFetchInFlight = false
                }
            }
        }
    }

    fun refreshRadioRateLimited(forceManual: Boolean = false) {
        if (preferences.state.value.personalOnlyMode) {
            radioFetchInFlight = false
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
                val engine = engineProvider() ?: return@launch
                lastRadioFetchAtMs = SystemClock.elapsedRealtime()
                runSuspendCatching { engine.fetchRadioMixes() }
                    .onSuccess { rawMixes ->
                        lastRadioFetchAtMs = SystemClock.elapsedRealtime()
                        val mixes = SonataViewModel.normalizeRadioMixShelves(rawMixes)
                        val existingMixes = _homeExploreState.value.radioMixShelves
                        if ((mixes.isNotEmpty() || existingMixes.isEmpty()) && mixes != existingMixes) {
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
                val engine = engineProvider() ?: run {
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
            val engine = engineProvider() ?: run {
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

    fun openMoodCategory(title: String, browseId: String = "", params: String = "") {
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
            val engine = engineProvider() ?: run {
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
                val rawShelves = runSuspendCatching {
                    engine.fetchMoodCategory(resolvedBrowseId, resolvedParams)
                }.onFailure { err ->
                    handleRateLimitIfNeeded(err)
                }.getOrDefault(emptyList())
                if (!isActive) return@launch
                val cleaned = SonataViewModel.normalizeAndMergeHomeShelves(rawShelves)
                if (cleaned.isNotEmpty()) {
                    _homeExploreState.update {
                        it.copy(
                            moodCategoryTitle = displayTitle,
                            moodCategoryShelves = cleaned,
                            moodCategoryLoading = false,
                        )
                    }
                    statusEmitter(displayTitle)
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

    fun clearMoodStateForOverlay() {
        _homeExploreState.update {
            it.copy(
                moodCategoryTitle = null,
                moodCategoryShelves = emptyList(),
                moodCategoryLoading = false,
            )
        }
    }

    fun filterDislikedShelves(dislikedIds: Set<String>) {
        _homeExploreState.update { state ->
            state.copy(
                shelves = filterDislikedFromShelves(state.shelves, dislikedIds),
                exploreShelves = filterDislikedFromShelves(state.exploreShelves, dislikedIds),
            )
        }
    }

    fun hydrateFromSwrCacheIfEmpty() {
        if (preferences.state.value.personalOnlyMode) return
        if (_homeExploreState.value.shelves.isNotEmpty()) return
        val dir = cacheDirProvider?.invoke() ?: return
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
        val dir = cacheDirProvider?.invoke() ?: return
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

    fun clearSwrCaches() {
        HomeFeedSwrCache.clearHomeExploreSwr(cacheDirProvider?.invoke())
    }

    fun resetOnAuthChange() {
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

    fun cancelJobsOnPersonalOnly() {
        clearSwrCaches()
        refreshJob?.cancel()
        radioRefreshJob?.cancel()
        homeMoodChipJob?.cancel()
        moodCategoryJob?.cancel()
        searchJob?.cancel()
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
        _searchState.update {
            it.copy(
                serverSearchResult = null,
                serverSearchLoading = false,
            )
        }
    }

    private suspend fun queryEnabledMetadataExtensions(
        engine: SonataEngineGateway,
        query: String,
    ): List<AndroidTrack> {
        val raw = runSuspendCatching { engine.extensionsSnapshotJson() }.getOrNull() ?: return emptyList()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val installed = root.optJSONArray("installed") ?: return emptyList()
        val enabledIds = buildList {
            for (i in 0 until installed.length()) {
                val obj = installed.optJSONObject(i) ?: continue
                val enabled = obj.optBoolean("enabled", false)
                val roles = obj.optJSONObject("roles")
                if (enabled && roles?.optBoolean("metadata", false) == true) {
                    val id = obj.optString("id")
                    if (id.isNotBlank()) add(id)
                }
            }
        }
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
