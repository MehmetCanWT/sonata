@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.floatingtabbar.FloatingTabBar
import dev.sonata.android.floatingtabbar.FloatingTabBarInlineBehavior
import dev.sonata.android.floatingtabbar.rememberFloatingTabBarScrollConnection
import dev.sonata.android.ui.BottomFadeScrim
import dev.sonata.android.ui.FLOATING_BAR_MAX_WIDTH
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.ui.components.HeldContextTarget
import dev.sonata.android.ui.components.SonataShareSheet
import dev.sonata.android.ui.components.SonataShareTarget
import dev.sonata.android.ui.components.WatchSessionSyncDialog
import dev.sonata.android.ui.player.AudioControlsSheet
import dev.sonata.android.ui.player.AudioPipelineModal
import dev.sonata.android.ui.player.EqualizerStudioSheet
import dev.sonata.android.ui.player.SleepTimerSheet
import dev.sonata.android.ui.screens.ArtistScreen
import dev.sonata.android.ui.screens.DownloadsManagerSheet
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidTrack


@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun SonataAppContent(
    settings: SonataSettingsState,
    appBackdrop: LayerBackdrop,
    vm: SonataViewModel,
    widgetLaunchFlow: StateFlow<WidgetLaunchEvent?>,
    onConsumeWidgetLaunch: () -> Unit,
) {
    val context = LocalContext.current
    val strings = LocalSonataStrings.current
    val navState by vm.navigationState.collectAsStateWithLifecycle()
    val collectionBrowseId by vm.collectionDetailState.collectSliceAsStateWithLifecycle { it.collectionBrowseId }
    val collectionOpen by vm.collectionDetailState.collectSliceAsStateWithLifecycle { it.collectionTitle != null }
    val moodCategoryOpen by vm.homeExploreState.collectSliceAsStateWithLifecycle { it.moodCategoryTitle != null }
    val artistOpen by vm.collectionDetailState.collectSliceAsStateWithLifecycle { it.artistPage != null || it.artistLoading }
    val hasActiveTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack != null }
    val hasAddToPlaylistTargets by vm.libraryState.collectSliceAsStateWithLifecycle { it.addToPlaylistTargets.isNotEmpty() }
    var showNowPlaying by rememberSaveable { mutableStateOf(false) }
    val pendingWidgetLaunch by widgetLaunchFlow.collectAsStateWithLifecycle()
    LaunchedEffect(pendingWidgetLaunch, hasActiveTrack) {
        val event = pendingWidgetLaunch ?: return@LaunchedEffect
        if (event.openNowPlaying && hasActiveTrack) {
            showNowPlaying = true
            onConsumeWidgetLaunch()
        }
    }
    var showAllMoods by remember { mutableStateOf(false) }
    var activePersonalMixId by remember { mutableStateOf<String?>(null) }
    var showListeningHistory by rememberSaveable { mutableStateOf(false) }
    var showFollowedArtists by rememberSaveable { mutableStateOf(false) }
    var showUserMenu by remember { mutableStateOf(false) }
    var showWatchSyncDialog by remember { mutableStateOf(false) }
    var showDownloadsSheet by remember { mutableStateOf(false) }
    var showAudioOutputSheet by remember { mutableStateOf(false) }
    var showAudioPipeline by remember { mutableStateOf(false) }
    var showEqualizerStudio by remember { mutableStateOf(false) }
    var showSleepTimer by remember { mutableStateOf(false) }
    var showAudioControls by remember { mutableStateOf(false) }
    var showEditPlaylistDialog by remember { mutableStateOf(false) }
    var pendingDeletePlaylist by remember { mutableStateOf<HeldContextTarget.AlbumOrPlaylistCard?>(null) }
    var isReorderingCollection by remember(collectionBrowseId) { mutableStateOf(false) }
    var detailSearchActive by remember(collectionBrowseId) { mutableStateOf(false) }
    var detailSearchQuery by remember(collectionBrowseId) { mutableStateOf("") }
    var detailSortOrder by remember(collectionBrowseId) { mutableStateOf(DetailTrackSortOrder.DEFAULT) }
    var trackOptionsTarget by remember { mutableStateOf<TrackMenuRequest?>(null) }
    var editMetadataTarget by remember { mutableStateOf<AndroidTrack?>(null) }
    var heldContextTarget by remember { mutableStateOf<HeldContextTarget?>(null) }
    var shareTarget by remember { mutableStateOf<SonataShareTarget?>(null) }
    var collectionPickerMeta by remember { mutableStateOf<HeldContextTarget.AlbumOrPlaylistCard?>(null) }
    var pendingAddToPlaylistBrowseId by remember { mutableStateOf<String?>(null) }
    var visiblePlaylistStatus by remember { mutableStateOf<String?>(null) }
    var visiblePlaylistStatusIsError by remember { mutableStateOf(false) }
    val tabBackStack = remember { mutableStateListOf<AndroidTab>() }
    val navigateToTab: (AndroidTab) -> Unit = { target ->
        val currentTab = vm.navigationState.value.activeTab
        if (target != AndroidTab.Radio) {
            activePersonalMixId = null
        }
        if (target != currentTab) {
            if (target == AndroidTab.Home) {
                tabBackStack.clear()
            } else if (currentTab != AndroidTab.Home) {
                tabBackStack.remove(target)
                tabBackStack.add(currentTab)
            }
        }
        vm.selectTab(target)
    }

    val localAudioPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            vm.scanLocalMusic()
        }
    }
    val requestLocalAudioPermission: () -> Unit = {
        localAudioPermissionLauncher.launch(
            dev.sonata.android.data.LocalMusicScanner.requiredReadAudioPermission(),
        )
    }
    val addLocalFolderLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            val folderPath = dev.sonata.android.data.LocalMusicScanner.folderPathFromTreeDocumentId(docId)
            if (folderPath != null) {
                vm.updateSettings { current ->
                    val clean = dev.sonata.android.data.LocalMusicScanner.normalizeFolderPath(folderPath)
                    val exists = current.localMusicFolders.any { it.equals(clean, ignoreCase = true) }
                    val updated = if (exists) current.localMusicFolders else current.localMusicFolders + clean
                    current.copy(localMusicFolders = updated)
                }
            }
        }
    }
    val downloadFolderLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            dev.sonata.android.data.runCatchingUnit {
                context.contentResolver.takePersistableUriPermission(treeUri, flags)
            }
            val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull().orEmpty()
            val displayPath = docId
                .substringAfter(':', docId)
                .trim('/')
                .ifBlank { "Music/Sonata" }
            vm.setDownloadFolderAndMove(
                treeUri = treeUri.toString(),
                displayPath = displayPath,
            )
        }
    }

    val homeListState = rememberLazyListState(
        cacheWindow = remember { LazyLayoutCacheWindow(ahead = 280.dp, behind = 0.dp) },
    )
    val exploreListState = rememberLazyListState(
        cacheWindow = remember { LazyLayoutCacheWindow(ahead = 280.dp, behind = 0.dp) },
    )
    // Prepare the next row of static Mix covers without retaining rows behind the viewport.
    val radioListState = rememberLazyListState(
        cacheWindow = remember { LazyLayoutCacheWindow(ahead = 320.dp, behind = 0.dp) },
    )
    val libraryListState = rememberLazyListState(
        cacheWindow = remember { LazyLayoutCacheWindow(ahead = 280.dp, behind = 0.dp) },
    )
    val searchListState = rememberLazyListState()
    val collectionListState = rememberLazyListState(
        cacheWindow = remember { LazyLayoutCacheWindow(ahead = 280.dp, behind = 0.dp) },
    )
    val moodCategoryListState = rememberLazyListState()

    val navBarScroll = rememberFloatingTabBarScrollConnection(
        initialIsInline = false,
        scrollThreshold = 42.dp,
        inlineBehavior = FloatingTabBarInlineBehavior.OnScrollDown,
    )

    val statusTopPadding = rememberSafeTopInset() + 8.dp
    val topBarHeight = statusTopPadding + TopBarContentHeight
    // Fixed bottom inset keyed only on activeTrack presence so FloatingTabBar collapse/expand
    // never triggers full LazyColumn relayout mid-fling.
    val navBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomBarInset = navBottomPadding +
        (if (hasActiveTrack) 144.dp else 92.dp)

    val hasOverlayOpen = showNowPlaying ||
        showUserMenu ||
        showFollowedArtists ||
        showDownloadsSheet ||
        showAudioOutputSheet ||
        showAudioPipeline ||
        showEqualizerStudio ||
        showSleepTimer ||
        showAudioControls ||
        trackOptionsTarget != null ||
        heldContextTarget != null ||
        hasAddToPlaylistTargets ||
        navState.showSettingsSheet ||
        navState.showProviderSignInPicker ||
        navState.showStatsScreen ||
        artistOpen

    LaunchedEffect(navState.personalOnlyMode, navState.activeTab) {
        if (navState.personalOnlyMode && navState.activeTab == AndroidTab.Explore) {
            navigateToTab(AndroidTab.Home)
        }
    }

    PendingAddToPlaylistEffect(
        vm = vm,
        pendingAddToPlaylistBrowseId = pendingAddToPlaylistBrowseId,
        onClearPending = { pendingAddToPlaylistBrowseId = null },
        onShowPlaylistStatus = { msg, isError ->
            visiblePlaylistStatus = msg
            visiblePlaylistStatusIsError = isError
        },
    )

    LaunchedEffect(visiblePlaylistStatus) {
        if (!visiblePlaylistStatus.isNullOrBlank()) {
            delay(if (visiblePlaylistStatusIsError) 2800L else 2000L)
            visiblePlaylistStatus = null
            visiblePlaylistStatusIsError = false
        }
    }

    if (trackOptionsTarget != null &&
        heldContextTarget == null &&
        !hasAddToPlaylistTargets &&
        !showNowPlaying &&
        !navState.showSettingsSheet
    ) {
        BackHandler { trackOptionsTarget = null }
    }

    if (showUserMenu &&
        heldContextTarget == null &&
        !hasAddToPlaylistTargets &&
        !showNowPlaying &&
        !navState.showSettingsSheet
    ) {
        BackHandler { showUserMenu = false }
    }

    if (navState.showProviderSignInPicker &&
        !showNowPlaying &&
        !navState.showLoginSheet
    ) {
        BackHandler { vm.dismissProviderSignInPicker() }
    }

    if (activePersonalMixId != null &&
        navState.activeTab == AndroidTab.Radio &&
        !collectionOpen &&
        !moodCategoryOpen &&
        !showAllMoods &&
        !showListeningHistory &&
        !hasOverlayOpen
    ) {
        BackHandler { activePersonalMixId = null }
    }

    SonataBackHandlerHost(
        vm = vm,
        hasOverlayOpen = hasOverlayOpen,
        collectionOpen = collectionOpen,
        moodCategoryOpen = moodCategoryOpen,
        showAllMoods = showAllMoods,
        showListeningHistory = showListeningHistory,
        activeTab = navState.activeTab,
        tabBackStack = tabBackStack,
        onCloseListeningHistory = { showListeningHistory = false },
        onCloseAllMoods = { showAllMoods = false },
    )

    val onboardingAuthState by vm.authState.collectAsStateWithLifecycle()
    var onboardingPendingSignIn by rememberSaveable { mutableStateOf(false) }
    var onboardingStep by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(
        onboardingAuthState.signedIn,
        navState.showLoginSheet,
        onboardingPendingSignIn,
        settings.onboardingCompleted,
    ) {
        if (onboardingPendingSignIn) {
            if (onboardingAuthState.signedIn) {
                if (!settings.onboardingCompleted) {
                    vm.updateSettings { it.copy(onboardingCompleted = true) }
                }
                onboardingPendingSignIn = false
                onboardingStep = 0
            } else if (!navState.showLoginSheet) {
                onboardingPendingSignIn = false
            }
        }
    }

    if (navState.showLoginSheet) {
        LoginScreenHost(vm = vm)
        return
    }

    val preferencesLoaded by vm.preferencesLoaded.collectAsStateWithLifecycle()
    if (!preferencesLoaded) {
        return
    }

    if (!settings.onboardingCompleted) {
        dev.sonata.android.ui.screens.OnboardingScreen(
            initialDisplayName = settings.userDisplayName,
            initialStep = onboardingStep,
            onStepChange = { onboardingStep = it },
            onCompleteWithSignIn = { displayName ->
                vm.updateSettings { it.copy(userDisplayName = displayName.trim(), personalOnlyMode = false) }
                if (onboardingAuthState.signedIn) {
                    onboardingStep = 0
                    vm.updateSettings { it.copy(onboardingCompleted = true) }
                } else {
                    onboardingStep = 1
                    onboardingPendingSignIn = true
                    vm.openLoginSheet(uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC)
                }
            },
            onCompleteWithLocalMode = { displayName ->
                onboardingStep = 0
                vm.updateSettings {
                    it.copy(
                        userDisplayName = displayName.trim(),
                        personalOnlyMode = true,
                        onboardingCompleted = true,
                    )
                }
            },
            onCompleteWithProviderSignIn = { displayName, provider ->
                vm.updateSettings { it.copy(userDisplayName = displayName.trim(), personalOnlyMode = false) }
                val alreadyConnected = onboardingAuthState.providerAccounts.any {
                    it.provider == provider && it.signedIn
                }
                if (alreadyConnected) {
                    onboardingStep = 0
                    vm.switchActiveProvider(provider)
                    vm.updateSettings { it.copy(onboardingCompleted = true) }
                } else {
                    onboardingStep = 1
                    onboardingPendingSignIn = true
                    vm.openLoginSheet(provider)
                }
            },
            onSkipSignIn = { displayName ->
                onboardingStep = 0
                vm.updateSettings { it.copy(userDisplayName = displayName.trim(), onboardingCompleted = true) }
            },
        )
        return
    }

    if (showDownloadsSheet) {
        val downloads by vm.downloads.collectAsStateWithLifecycle()
        val activeDownloads by vm.activeDownloads.collectAsStateWithLifecycle()
        val downloadsTotalBytes by vm.downloadsTotalBytes.collectAsStateWithLifecycle()
        val smartSyncStatus by vm.smartSyncStatus.collectAsStateWithLifecycle()
        DownloadsManagerSheet(
            downloads = downloads,
            activeDownloads = activeDownloads,
            totalBytes = downloadsTotalBytes,
            wifiOnly = settings.wifiOnlyDownloads,
            exportToMusic = settings.exportDownloads,
            onToggleWifiOnly = { vm.updateSettings { it.copy(wifiOnlyDownloads = !it.wifiOnlyDownloads) } },
            onToggleExportToMusic = { vm.updateSettings { it.copy(exportDownloads = !it.exportDownloads) } },
            onPlayOfflineTrack = { rec ->
                vm.playDownloadedTrack(rec)
                showDownloadsSheet = false
            },
            onPlayAllOffline = {
                downloads.firstOrNull()?.let { first ->
                    vm.playDownloadedTrack(first)
                    showDownloadsSheet = false
                }
            },
            onCancelActiveDownload = vm::cancelDownload,
            onRemoveDownload = vm::removeDownload,
            onClearAllDownloads = vm::clearAllDownloads,
            onDismiss = { showDownloadsSheet = false },
            smartSyncEnabled = settings.smartOfflineSyncEnabled,
            smartSyncStorageLimitGb = settings.smartSyncStorageLimitGb,
            smartSyncStatus = smartSyncStatus,
            onTriggerSmartSync = { vm.triggerSmartOfflineSync(manual = true) },
            onCancelSmartSync = vm::cancelSmartOfflineSync,
        )
    }

    if (showAudioOutputSheet) {
        val outputDevice by vm.activeOutputDevice.collectAsStateWithLifecycle()
        val pipelineInfo by vm.audioPipelineInfo.collectAsStateWithLifecycle()
        dev.sonata.android.ui.player.AudioOutputSheet(
            userDisplayName = settings.userDisplayName,
            activeOutputDevice = outputDevice,
            audioPipelineInfo = pipelineInfo,
            appLanguage = settings.appLanguage,
            onOpenAudioPipeline = {
                showAudioOutputSheet = false
                showAudioPipeline = true
            },
            onDismiss = { showAudioOutputSheet = false },
        )
    }

    if (showAudioPipeline) {
        val audioPipelineInfo by vm.audioPipelineInfo.collectAsStateWithLifecycle()
        AudioPipelineModal(
            info = audioPipelineInfo,
            onDismiss = { showAudioPipeline = false },
            onOpenEqualizerStudio = {
                showAudioPipeline = false
                showEqualizerStudio = true
            },
        )
    }

    if (showSleepTimer) {
        val sleepTimerRemaining by vm.sleepTimerRemainingMinutes.collectAsStateWithLifecycle()
        SleepTimerSheet(
            remainingMinutes = sleepTimerRemaining,
            onSelectMinutes = { mins ->
                vm.setSleepTimer(mins)
                showSleepTimer = false
            },
            onDismiss = { showSleepTimer = false },
        )
    }

    if (showAudioControls) {
        AudioControlsSheet(
            speed = settings.playbackSpeed,
            skipSilence = settings.skipSilenceEnabled,
            onSpeedChange = { speed -> vm.updateSettings { it.copy(playbackSpeed = speed) } },
            onSkipSilenceToggle = { enabled -> vm.updateSettings { it.copy(skipSilenceEnabled = enabled) } },
            onDismiss = { showAudioControls = false },
            onOpenEqualizerStudio = {
                showAudioControls = false
                showEqualizerStudio = true
            },
        )
    }

    if (showEqualizerStudio) {
        val eqPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
        EqualizerStudioSheet(
            settings = settings,
            isPlaying = eqPlaying,
            onUpdateEqualizer = vm::updateEqualizerState,
            onApplyPreset = vm::applyEqPreset,
            onImportAutoEq = vm::importAutoEqProfile,
            onUpdateSettings = vm::updateSettings,
            onResetEqualizer = vm::resetEqualizer,
            onSetSpectrumActive = vm::setEqSpectrumActive,
            onReadSpectrum = vm::readEqSpectrum,
            onDismiss = { showEqualizerStudio = false },
        )
    }

    if (showEditPlaylistDialog && !collectionBrowseId.isNullOrBlank()) {
        EditPlaylistDialogHost(
            vm = vm,
            onDismiss = { showEditPlaylistDialog = false },
        )
    }

    pendingDeletePlaylist?.let { deleteTarget ->
        val dialogTokens = LocalLunariaColors.current
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDeletePlaylist = null },
            containerColor = dialogTokens.eclipseSurface,
            title = {
                Text(
                    text = strings.deletePlaylistConfirmTitle,
                    color = dialogTokens.onSurfacePrimary,
                )
            },
            text = {
                Text(
                    text = strings.deletePlaylistConfirmMessage(deleteTarget.title),
                    color = dialogTokens.onSurfaceSecondary,
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        vm.deletePlaylist(deleteTarget.browseId, deleteTarget.title)
                        pendingDeletePlaylist = null
                    },
                ) {
                    Text(strings.deleteAction, color = dialogTokens.destructive)
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingDeletePlaylist = null }) {
                    Text(strings.cancel, color = dialogTokens.onSurfaceSecondary)
                }
            },
        )
    }

    UpdateAvailableDialogHost(vm = vm)
    ExtensionVerificationDialogHost(vm = vm)

    val artistWindowBg = MaterialTheme.colorScheme.background
    val artistBackdrop = rememberLayerBackdrop {
        drawRect(artistWindowBg)
        drawContent()
    }
    val mixDetailBackdrop = rememberLayerBackdrop {
        drawRect(artistWindowBg)
        drawContent()
    }
    val mixDetailOpen = activePersonalMixId != null &&
        navState.activeTab == AndroidTab.Radio &&
        !collectionOpen &&
        !moodCategoryOpen &&
        !showAllMoods &&
        !showListeningHistory
    val activeOverlayBackdrop = when {
        artistOpen -> artistBackdrop
        mixDetailOpen -> mixDetailBackdrop
        else -> appBackdrop
    }

    val openTrackHeldMenu: (AndroidTrack, Int?, Rect?) -> Unit = { track, trackNumber, bounds ->
        val coverUrl = vm.collectionDetailState.value.collectionCoverUrl
        val resolvedTrack = if (track.thumbnailUrl.isNullOrBlank() && !coverUrl.isNullOrBlank()) {
            track.copy(thumbnailUrl = coverUrl)
        } else {
            track
        }
        heldContextTarget = HeldContextTarget.TrackRow(
            track = resolvedTrack,
            trackNumber = trackNumber,
            isExplicit = resolvedTrack.isExplicit,
            anchorBounds = bounds,
        )
    }
    val openCardHeldMenu: (AndroidHomeCard, String?, Boolean, Rect?) -> Unit = { card, eyebrow, isTopPickTall, bounds ->
        val cardTrack = card.track
        if (cardTrack != null && (card.kind == AndroidHomeCardKind.SONG || card.kind == AndroidHomeCardKind.VIDEO)) {
            heldContextTarget = HeldContextTarget.TrackRow(
                track = cardTrack,
                isExplicit = cardTrack.isExplicit,
                anchorBounds = bounds,
            )
        } else {
            heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                browseId = card.id,
                title = card.title,
                subtitle = card.subtitle,
                coverUrl = card.thumbnailUrl,
                isAlbum = card.kind == AndroidHomeCardKind.ALBUM,
                eyebrow = eyebrow,
                isTopPickTall = isTopPickTall,
                anchorBounds = bounds,
            )
        }
    }

    val themeTokens = LocalLunariaColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(themeTokens.pageBackdropBrush),
    ) {
        // Scrollable backdrop source sampled by sibling floating Liquid Glass overlays
        // (ArtistScreen renders as its own sibling outside appBackdrop so floating Liquid Glass never cycles).
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(appBackdrop),
        ) {
            val topPad = when {
                collectionOpen || moodCategoryOpen -> topBarHeight + 8.dp
                navState.activeTab == AndroidTab.Search && !showAllMoods && !showListeningHistory -> topBarHeight + 10.dp
                themeTokens.isBasic -> topBarHeight + 4.dp
                else -> statusTopPadding + 8.dp
            }
            val contentPadding = PaddingValues(top = topPad, bottom = bottomBarInset)

            when {
                collectionOpen -> DetailScreenHost(
                    vm = vm,
                    settings = settings,
                    listState = collectionListState,
                    contentPadding = contentPadding,
                    navBarScroll = navBarScroll,
                    isReorderingCollection = isReorderingCollection,
                    searchQuery = detailSearchQuery,
                    sortOrder = detailSortOrder,
                    onExitReordering = { isReorderingCollection = false },
                    onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                    onTrackLongClick = { track, trackNum, bounds -> openTrackHeldMenu(track, trackNum, bounds) },
                    onMoreOptions = { target -> heldContextTarget = target },
                )

                moodCategoryOpen -> MoodCategoryHost(
                    vm = vm,
                    contentPadding = contentPadding,
                    listState = moodCategoryListState,
                    navBarScroll = navBarScroll,
                    onCardLongClick = openCardHeldMenu,
                    onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                    onTrackLongClick = { track, idx, bounds -> openTrackHeldMenu(track, idx, bounds) },
                    onOpenVideoNowPlaying = { showNowPlaying = true },
                )

                showAllMoods -> AllMoodsHost(
                    vm = vm,
                    animatedArtwork = settings.animatedArtwork,
                    contentPadding = PaddingValues(top = topBarHeight + 8.dp, bottom = bottomBarInset),
                    navBarScroll = navBarScroll,
                    onCloseAllMoods = { showAllMoods = false },
                )

                showListeningHistory -> ListeningHistoryHost(
                    vm = vm,
                    contentPadding = PaddingValues(top = topBarHeight + 8.dp, bottom = bottomBarInset),
                    navBarScroll = navBarScroll,
                    onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                    onTrackLongClick = { track, idx, bounds ->
                        heldContextTarget = HeldContextTarget.TrackRow(
                            track = track,
                            trackNumber = idx,
                            isExplicit = track.isExplicit,
                            fromLastPlayed = true,
                            anchorBounds = bounds,
                        )
                    },
                )

                else -> {
                    val tabStateHolder = rememberSaveableStateHolder()
                    tabStateHolder.SaveableStateProvider(key = navState.activeTab) {
                        when (navState.activeTab) {
                            AndroidTab.Home -> HomeTabHost(
                                vm = vm,
                                settings = settings,
                                listState = homeListState,
                                contentPadding = contentPadding,
                                navBarScroll = navBarScroll,
                                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                                onTrackLongClick = { track, bounds -> openTrackHeldMenu(track, null, bounds) },
                                onLastPlayedTrackLongClick = { track, bounds ->
                                    heldContextTarget = HeldContextTarget.TrackRow(
                                        track = track,
                                        trackNumber = null,
                                        isExplicit = track.isExplicit,
                                        fromLastPlayed = true,
                                        anchorBounds = bounds,
                                    )
                                },
                                onCardLongClick = openCardHeldMenu,
                                onPlaylistLongClick = { playlist, bounds ->
                                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                                        browseId = playlist.id,
                                        title = playlist.name,
                                        subtitle = strings.playlistLabel,
                                        coverUrl = playlist.thumbnailUrl,
                                        isAlbum = false,
                                        eyebrow = strings.playlistLabel,
                                        isTopPickTall = false,
                                        anchorBounds = bounds,
                                    )
                                },
                                onPinnedLongClick = { entry, bounds ->
                                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                                        browseId = entry.id,
                                        title = entry.title,
                                        subtitle = entry.subtitle,
                                        coverUrl = entry.coverUrl,
                                        isAlbum = entry.isAlbum,
                                        eyebrow = dev.sonata.android.ui.i18n.localizeKindLabel(entry.kindLabel, strings),
                                        isTopPickTall = false,
                                        anchorBounds = bounds,
                                    )
                                },
                                onShowAllMoods = { showAllMoods = true },
                                onOpenVideoNowPlaying = { showNowPlaying = true },
                            )

                            AndroidTab.Explore -> ExploreTabHost(
                                vm = vm,
                                settings = settings,
                                listState = exploreListState,
                                contentPadding = contentPadding,
                                navBarScroll = navBarScroll,
                                onCardLongClick = { card, bounds -> openCardHeldMenu(card, null, false, bounds) },
                                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                                onTrackLongClick = { track, idx, bounds -> openTrackHeldMenu(track, idx, bounds) },
                                onOpenVideoNowPlaying = { showNowPlaying = true },
                            )

                            AndroidTab.Radio -> {
                                TrackScrollActivity(radioListState)
                                RadioTabHost(
                                    vm = vm,
                                    settings = settings,
                                    contentPadding = contentPadding,
                                    listState = radioListState,
                                    navBarScroll = navBarScroll,
                                    selectedMixId = null,
                                    onSelectedMixIdChange = { activePersonalMixId = it },
                                    onCardLongClick = { card, bounds -> openCardHeldMenu(card, strings.radioMixEyebrow, false, bounds) },
                                )
                            }

                            AndroidTab.Library -> LibraryTabHost(
                                vm = vm,
                                settings = settings,
                                listState = libraryListState,
                                contentPadding = contentPadding,
                                navBarScroll = navBarScroll,
                                onPlaylistLongClick = { playlist, bounds ->
                                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                                        browseId = playlist.id,
                                        title = playlist.name,
                                        subtitle = if (playlist.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID) strings.offlineLibrary else strings.playlistLabel,
                                        coverUrl = playlist.thumbnailUrl,
                                        isAlbum = false,
                                        eyebrow = strings.playlistLabel,
                                        isTopPickTall = false,
                                        anchorBounds = bounds,
                                    )
                                },
                                onRequestLocalPermission = requestLocalAudioPermission,
                                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                                onTrackLongClick = { track, bounds -> openTrackHeldMenu(track, null, bounds) },
                            )

                            AndroidTab.Search -> SearchTabHost(
                                vm = vm,
                                settings = settings,
                                listState = searchListState,
                                contentPadding = contentPadding,
                                navBarScroll = navBarScroll,
                                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                                onTrackLongClick = { track, bounds -> openTrackHeldMenu(track, null, bounds) },
                            )
                        }
                    }
                }
            }
        }

        // Full-screen Personal Mix Detail rendered as a sibling outside appBackdrop (never nests layerBackdrops)
        if (mixDetailOpen && !artistOpen) {
            PersonalMixDetailHost(
                vm = vm,
                settings = settings,
                mixId = activePersonalMixId!!,
                backdrop = mixDetailBackdrop,
                contentPadding = PaddingValues(top = 0.dp, bottom = bottomBarInset),
                navBarScroll = navBarScroll,
                onBack = { activePersonalMixId = null },
            )
        }

        // Full-screen ArtistScreen rendered as a sibling outside appBackdrop (never nests layerBackdrops)
        if (artistOpen) {
            ArtistScreenHost(
                vm = vm,
                settings = settings,
                artistBackdrop = artistBackdrop,
                bottomBarInset = bottomBarInset,
                navBarScroll = navBarScroll,
                hasBlockingOverlay = showNowPlaying ||
                    navState.showSettingsSheet ||
                    navState.showStatsScreen ||
                    showUserMenu ||
                    trackOptionsTarget != null ||
                    heldContextTarget != null ||
                    hasAddToPlaylistTargets ||
                    showDownloadsSheet ||
                    showAudioOutputSheet ||
                    showAudioPipeline ||
                    showEqualizerStudio ||
                    showSleepTimer ||
                    showAudioControls ||
                    collectionOpen,
                onShareTarget = { target -> shareTarget = target },
                onStatusMessage = { msg -> visiblePlaylistStatus = msg },
                onAvatarClick = { showUserMenu = true },
                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                onTrackLongClick = { track, trackNum, bounds -> openTrackHeldMenu(track, trackNum, bounds) },
                onReleaseLongClick = { release, bounds ->
                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                        browseId = release.id,
                        title = release.title,
                        subtitle = release.subtitle,
                        coverUrl = release.thumbnailUrl,
                        isAlbum = release.kindLabel.equals("Album", ignoreCase = true) ||
                            release.kindLabel.equals("Single", ignoreCase = true) ||
                            release.kindLabel.equals(strings.albumLabel, ignoreCase = true) ||
                            release.kindLabel.equals(strings.singleLabel, ignoreCase = true),
                        eyebrow = release.kindLabel,
                        isTopPickTall = false,
                        anchorBounds = bounds,
                    )
                },
            )
        }

        // Top progressive fade scrim behind floating top-bar controls when scrolled
        val topBarCollapsible = !collectionOpen &&
            !moodCategoryOpen &&
            !showAllMoods &&
            !showListeningHistory &&
            navState.activeTab != AndroidTab.Search
        val topCollapsePx = with(androidx.compose.ui.platform.LocalDensity.current) { 72.dp.toPx() }.coerceAtLeast(1f)
        val activeTabListState = when (navState.activeTab) {
            AndroidTab.Home -> homeListState
            AndroidTab.Explore -> exploreListState
            AndroidTab.Radio -> radioListState
            AndroidTab.Library -> libraryListState
            else -> searchListState
        }
        val topBarCollapseProvider: () -> Float = remember(topBarCollapsible, activeTabListState, topCollapsePx) {
            {
                if (topBarCollapsible) {
                    if (activeTabListState.firstVisibleItemIndex > 0) {
                        1f
                    } else {
                        (activeTabListState.firstVisibleItemScrollOffset / topCollapsePx).coerceIn(0f, 1f)
                    }
                } else {
                    0f
                }
            }
        }
        TopFadeBlurOverlay(
            activeListState = when {
                collectionOpen -> collectionListState
                moodCategoryOpen -> moodCategoryListState
                else -> activeTabListState
            },
            alwaysScrolled = showAllMoods || showListeningHistory,
            enabled = !collectionOpen && !artistOpen && !mixDetailOpen,
            pageColor = MaterialTheme.colorScheme.background,
            topHeight = if (topBarCollapsible) statusTopPadding + 10.dp else topBarHeight,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        // Floating sibling top chrome (hidden when ArtistScreen or Mix Detail owns its full-bleed header)
        if (!artistOpen && !mixDetailOpen) {
            FloatingTopChromeHost(
                vm = vm,
                showAllMoods = showAllMoods,
                showListeningHistory = showListeningHistory,
                onCloseListeningHistory = { showListeningHistory = false },
                onCloseAllMoods = { showAllMoods = false },
                onOpenHistory = {
                    showAllMoods = false
                    vm.closeMoodCategory()
                    vm.closeCollection()
                    vm.refreshListeningHistory()
                    showListeningHistory = true
                },
                scrollCollapseProvider = topBarCollapseProvider,
                detailSearchActive = detailSearchActive,
                detailSearchQuery = detailSearchQuery,
                detailSortOrder = detailSortOrder,
                onToggleDetailSearch = {
                    val next = !detailSearchActive
                    detailSearchActive = next
                    if (!next) detailSearchQuery = ""
                },
                onDetailSearchQueryChange = { detailSearchQuery = it },
                onDetailSortOrderChange = { detailSortOrder = it },
                onDetailMoreClick = {
                    val detailState = vm.collectionDetailState.value
                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                        browseId = detailState.collectionBrowseId.orEmpty(),
                        title = detailState.collectionTitle.orEmpty(),
                        subtitle = detailState.collectionSubtitle.orEmpty(),
                        coverUrl = detailState.collectionCoverUrl,
                        isAlbum = isCollectionAlbumDetail(
                            detailState.collectionKindLabel,
                            detailState.collectionBrowseId.orEmpty(),
                            strings,
                        ),
                        eyebrow = detailState.collectionKindLabel,
                    )
                },
                onShareCollection = { shareTarget = it },
                onAvatarClick = { showUserMenu = true },
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }

        // Bottom fade scrim behind the floating Liquid Glass navigation bar
        BottomFadeScrim(
            withMiniPlayer = hasActiveTrack,
            pageColor = MaterialTheme.colorScheme.background,
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        // Floating Liquid Glass Tab Bar + MiniPlayer + circular Search pill + Connect Indicator
        CompositionLocalProvider(LocalAppBackdrop provides activeOverlayBackdrop) {
            BottomNavAndConnectHost(
                vm = vm,
                appLanguage = settings.appLanguage,
                navBarScroll = navBarScroll,
                onNavigateTab = { tab ->
                    showAllMoods = false
                    showListeningHistory = false
                    vm.closeMoodCategory()
                    vm.closeArtist()
                    navigateToTab(tab)
                },
                onExpandNowPlaying = { showNowPlaying = true },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = FLOATING_BAR_MAX_WIDTH)
                    .fillMaxWidth(),
            )
        }

        // Liquid Glass 3-dot Track Options Menu (sibling OUTSIDE appBackdrop & ArtistScreen — zero RenderNode cycles)
        if (trackOptionsTarget != null) {
            TrackOptionsHost(
                vm = vm,
                target = trackOptionsTarget,
                backdrop = activeOverlayBackdrop,
                onDismiss = { trackOptionsTarget = null },
                onShare = { shareTarget = it },
                onShowAudioPipeline = { showAudioPipeline = true },
                onEditMetadata = { editMetadataTarget = it },
            )
        }
        editMetadataTarget?.let { metaTrack ->
            dev.sonata.android.ui.components.LocalMetadataEditorDialog(
                track = metaTrack,
                onLoadTags = vm::readLocalTrackMetadata,
                onSaveTags = vm::saveLocalTrackMetadata,
                onDismiss = { editMetadataTarget = null },
            )
        }

        // Held Long-Press Context Menu (sibling OUTSIDE appBackdrop & ArtistScreen — zero RenderNode cycles)
        CompositionLocalProvider(LocalAppBackdrop provides activeOverlayBackdrop) {
            HeldContextMenuHost(
                vm = vm,
                target = heldContextTarget,
                backdrop = activeOverlayBackdrop,
                onToggleReordering = { isReorderingCollection = !isReorderingCollection },
                onEditPlaylist = { showEditPlaylistDialog = true },
                onDeletePlaylist = { col -> pendingDeletePlaylist = col },
                onDismiss = { heldContextTarget = null },
                onShare = { shareTarget = it },
                onShowAudioPipeline = { showAudioPipeline = true },
                onSetCollectionPickerMeta = { collectionPickerMeta = it },
                onSetPendingAddBrowseId = { pendingAddToPlaylistBrowseId = it },
            )
        }

        // Floating Liquid Glass Account Menu (sibling OUTSIDE appBackdrop & ArtistScreen — zero RenderNode cycles)
        UserMenuHost(
            vm = vm,
            visible = showUserMenu,
            backdrop = activeOverlayBackdrop,
            onDismiss = { showUserMenu = false },
            onOpenDownloads = { showDownloadsSheet = true },
            onOpenHistory = {
                showAllMoods = false
                vm.closeCollection()
                vm.refreshListeningHistory()
                showListeningHistory = true
            },
            onOpenFollowedArtists = {
                showAllMoods = false
                showListeningHistory = false
                vm.closeMoodCategory()
                vm.closeCollection()
                vm.closeArtist()
                vm.refreshFollowedArtists()
                showFollowedArtists = true
            },
        )

        // Floating Platform Sign-In Picker (Deezer, TIDAL, Qobuz, YouTube Music)
        ProviderSignInPickerHost(
            vm = vm,
            visible = navState.showProviderSignInPicker,
            backdrop = activeOverlayBackdrop,
            onDismiss = vm::dismissProviderSignInPicker,
        )

        // Full-screen Followed Artists manager (yields smoothly when opening an artist or album)
        AnimatedVisibility(
            visible = showFollowedArtists && !artistOpen && !collectionOpen,
            enter = slideInVertically(tween(240)) { it / 8 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(200)) { it / 8 } + fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
            FollowedArtistsHost(
                vm = vm,
                hasBlockingOverlay = showNowPlaying ||
                    navState.showSettingsSheet ||
                    navState.showStatsScreen ||
                    showUserMenu ||
                    showDownloadsSheet ||
                    showAudioOutputSheet ||
                    showAudioPipeline ||
                    showEqualizerStudio ||
                    showSleepTimer ||
                    showAudioControls,
                onBack = { showFollowedArtists = false },
                onStatusMessage = { msg -> visiblePlaylistStatus = msg },
            )
        }

        if (showWatchSyncDialog) {
            WatchSessionSyncDialog(
                appLanguage = settings.appLanguage,
                onDismiss = { showWatchSyncDialog = false },
            )
        }

        // Full-screen monochrome grouped Settings Page
        AnimatedVisibility(
            visible = navState.showSettingsSheet,
            enter = slideInVertically(tween(240)) { it / 8 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(200)) { it / 8 } + fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
            SettingsSheetHost(
                vm = vm,
                settings = settings,
                onRequestLocalPermission = requestLocalAudioPermission,
                onAddLocalMusicFolder = { addLocalFolderLauncher.launch(null) },
                onPickDownloadFolder = {
                    val initialUri = settings.downloadFolderTreeUri
                        .takeIf { it.isNotBlank() }
                        ?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
                    downloadFolderLauncher.launch(initialUri)
                },
                onOpenEqualizerStudio = { showEqualizerStudio = true },
                onOpenAudioPipeline = { showAudioPipeline = true },
                onOpenWatchSync = { showWatchSyncDialog = true },
            )
        }

        // Full-screen On-Device Listening Stats
        AnimatedVisibility(
            visible = navState.showStatsScreen,
            enter = slideInVertically(tween(240)) { it / 8 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(200)) { it / 8 } + fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
            StatsScreenHost(vm = vm, appLanguage = settings.appLanguage)
        }

        // Full-screen Self-Hosted Music Servers manager & browser
        AnimatedVisibility(
            visible = navState.showServersSheet && !collectionOpen && !artistOpen,
            enter = slideInVertically(tween(240)) { it / 8 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(200)) { it / 8 } + fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
            ServersScreenHost(vm = vm, appLanguage = settings.appLanguage)
        }

        // Fullscreen Pull-Up NowPlayingScreen
        AnimatedVisibility(
            visible = showNowPlaying && hasActiveTrack,
            enter = slideInVertically(
                animationSpec = spring(dampingRatio = 0.86f, stiffness = 360f),
                initialOffsetY = { it },
            ) + fadeIn(tween(200)),
            exit = slideOutVertically(
                animationSpec = spring(dampingRatio = 0.92f, stiffness = 400f),
                targetOffsetY = { it },
            ) + fadeOut(tween(180)),
            modifier = Modifier.fillMaxSize(),
        ) {
            NowPlayingHost(
                vm = vm,
                settings = settings,
                showNowPlaying = showNowPlaying,
                onOpenAudioControls = { showAudioControls = true },
                onOpenSleepTimer = { showSleepTimer = true },
                onOpenAudioPipeline = { showAudioPipeline = true },
                onOpenEqualizerStudio = { showEqualizerStudio = true },
                onOpenAudioOutput = { showAudioOutputSheet = true },
                onShareTrack = { shareTarget = it },
                onStatusMessage = { msg -> visiblePlaylistStatus = msg },
                onDismiss = {
                    vm.setVideoFullscreen(false)
                    showNowPlaying = false
                },
            )
        }

        // Visual Share Card modal (Song / Album / Playlist / Artist)
        SonataShareSheet(
            target = shareTarget,
            backdrop = activeOverlayBackdrop,
            onDismiss = { shareTarget = null },
            onStatusMessage = { msg -> visiblePlaylistStatus = msg },
        )

        // Full-screen Add to Playlist picker (rendered above NowPlaying & ArtistScreen)
        AddToPlaylistHost(
            vm = vm,
            visible = hasAddToPlaylistTargets,
            overrideTitle = collectionPickerMeta?.title,
            overrideSubtitle = collectionPickerMeta?.subtitle,
            overrideCoverUrl = collectionPickerMeta?.coverUrl,
            appLanguage = settings.appLanguage,
            onClearMeta = { collectionPickerMeta = null },
        )

        // Brief floating feedback pill when tracks are added to a playlist
        AnimatedVisibility(
            visible = !visiblePlaylistStatus.isNullOrBlank(),
            enter = slideInVertically(tween(220)) { it / 2 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(180)) { it / 2 } + fadeOut(tween(150)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 112.dp, start = 20.dp, end = 20.dp),
        ) {
            Row(
                modifier = Modifier
                    .clip(CapsulePillShape)
                    .background(themeTokens.eclipseSurface.copy(alpha = 0.96f))
                    .border(
                        0.75.dp,
                        if (visiblePlaylistStatusIsError) {
                            themeTokens.destructive.copy(alpha = 0.55f)
                        } else {
                            themeTokens.cardStroke
                        },
                        CapsulePillShape,
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (visiblePlaylistStatusIsError) SonataIcons.Close else SonataIcons.Check,
                    contentDescription = null,
                    tint = if (visiblePlaylistStatusIsError) themeTokens.destructive else themeTokens.petalLavender,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = visiblePlaylistStatus.orEmpty(),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                    color = themeTokens.onSurfacePrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
