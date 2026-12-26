/*
 * Dedicated Personalized Mix tab & Playlist Detail screen for Sonata Android
 * (all 3 themes: Basic, Crimson Reliquary, Material 3).
 *
 * - 8 permanent personalized mixes with localized 2K studio covers (TR/EN/RU)
 * - Full-screen Playlist Detail mode honoring settings.fullScreenCoverArt && settings.fullScreenDetailCover
 * - Seamless looping Motion Art videos (res/raw) when animatedArtwork is enabled
 * - Stable daily snapshots: pull-to-refresh syncs without scrambling the day's mixes
 * - One-tap "Save to Library" syncing automatically to the active streaming platform account
 * - Per-track/artist "Don't recommend again" exclusions + Pause/Reset Listening History controls
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.LocalAppBackdrop
import dev.sonata.android.LocalGlassDarkSurface
import dev.sonata.android.TrackScrollActivity
import dev.sonata.android.adaptiveLiquidGlass
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.contrastingForegroundFor
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.i18n.MixUiStrings
import dev.sonata.android.ui.i18n.localizeMixReason
import dev.sonata.android.ui.i18n.localizePersonalMixSubtitle
import dev.sonata.android.ui.i18n.localizePersonalMixTitle
import dev.sonata.android.ui.i18n.mixUiStrings
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.smoothScrimBrush
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.viewmodel.PersonalMixesUiState
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidMixExclusion
import uniffi.sonata_android.AndroidMixTrack
import uniffi.sonata_android.AndroidPersonalMix
import uniffi.sonata_android.AndroidTrack

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RadioMixesScreen(
    @Suppress("UNUSED_PARAMETER") homeShelves: List<AndroidHomeShelf>,
    activeTrack: AndroidTrack?,
    contentPadding: PaddingValues,
    @Suppress("UNUSED_PARAMETER") onStartQuickRadio: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onCardClick: (AndroidHomeCard) -> Unit,
    @Suppress("UNUSED_PARAMETER") onCardLongClick: (AndroidHomeCard, Rect?) -> Unit = { _, _ -> },
    @Suppress("UNUSED_PARAMETER") onMoodQueryClick: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    @Suppress("UNUSED_PARAMETER") radioMixShelves: List<AndroidHomeShelf> = emptyList(),
    @Suppress("UNUSED_PARAMETER") lastPlayedTracks: List<AndroidTrack> = emptyList(),
    refreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onStartTrackRadio: (AndroidTrack) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onStartPersonalStation: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onStartDiscoveryStation: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") personalOnlyMode: Boolean = false,
    appLanguage: AppLanguage = AppLanguage.SYSTEM,
    animatedArtwork: Boolean = true,
    fullScreenCoverArt: Boolean = true,
    showHeader: Boolean = true,
    selectedMixId: String? = null,
    onSelectedMixIdChange: ((String?) -> Unit)? = null,
    personalMixesState: PersonalMixesUiState = PersonalMixesUiState(),
    onLoadMixes: (Boolean) -> Unit = {},
    onRefreshSingleMix: (String) -> Unit = {},
    onEnqueueMix: (AndroidPersonalMix) -> Unit = {},
    onPlayMixNow: (AndroidPersonalMix) -> Unit = {},
    onPlayTrackInMix: (AndroidTrack, List<AndroidTrack>) -> Unit = { _, _ -> },
    onSaveMixToLibrary: (AndroidPersonalMix) -> Unit = {},
    onExcludeFromMixes: (String, String, String) -> Unit = { _, _, _ -> },
    onRemoveMixExclusion: (String, String) -> Unit = { _, _ -> },
    onSetHistoryPaused: (Boolean) -> Unit = {},
    onClearHistory: () -> Unit = {},
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val mixStrings = remember(appLanguage) { mixUiStrings(appLanguage) }
    var internalSelectedMixId by remember { mutableStateOf<String?>(null) }
    val activeMixId = if (onSelectedMixIdChange != null) selectedMixId else internalSelectedMixId
    val setActiveMixId: (String?) -> Unit = { id ->
        if (onSelectedMixIdChange != null) onSelectedMixIdChange(id) else internalSelectedMixId = id
    }
    var showPrivacySheet by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        onLoadMixes(false)
    }

    val selectedMix = remember(personalMixesState.mixes, activeMixId) {
        activeMixId?.let { id -> personalMixesState.mixes.firstOrNull { it.id == id } }
    }

    if (showPrivacySheet) {
        MixPrivacyBottomSheet(
            strings = mixStrings,
            historyPaused = personalMixesState.historyPaused,
            exclusions = personalMixesState.exclusions,
            onTogglePaused = onSetHistoryPaused,
            onResetHistory = {
                onClearHistory()
                setActiveMixId(null)
            },
            onRemoveExclusion = onRemoveMixExclusion,
            onDismiss = { showPrivacySheet = false },
        )
    }

    if (selectedMix != null) {
        PersonalMixPlaylistDetailScreen(
            mix = selectedMix,
            activeTrackId = activeTrack?.id,
            appLanguage = appLanguage,
            strings = mixStrings,
            contentPadding = contentPadding,
            fullScreenCoverArt = fullScreenCoverArt,
            animatedArtwork = animatedArtwork,
            isRefreshing = personalMixesState.refreshingMixId == selectedMix.id,
            isSaving = personalMixesState.savingMixId == selectedMix.id,
            isSaved = selectedMix.id in personalMixesState.savedMixIds,
            onBack = { setActiveMixId(null) },
            onEnqueue = { onEnqueueMix(selectedMix) },
            onPlayNow = { onPlayMixNow(selectedMix) },
            onSave = { onSaveMixToLibrary(selectedMix) },
            onRefreshMix = { onRefreshSingleMix(selectedMix.id) },
            onPlayTrack = { track ->
                onPlayTrackInMix(track, selectedMix.tracks.map { it.track })
            },
            onExclude = onExcludeFromMixes,
            modifier = modifier,
        )
        return
    }

    val columns = if (LocalConfiguration.current.screenWidthDp >= 600) 3 else 2
    val mixRows = remember(personalMixesState.mixes, columns) {
        personalMixesState.mixes.chunked(columns)
    }
    val headingStyle = when (tokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> MaterialTheme.typography.displayLarge.copy(
            fontFamily = FontFamily.Serif,
        )
        DesignTheme.MATERIAL_3 -> MaterialTheme.typography.displayMedium.copy(
            fontWeight = FontWeight.ExtraBold,
        )
        DesignTheme.BASIC -> MaterialTheme.typography.displayLarge.copy(
            fontSize = 34.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.5).sp,
        )
    }
    // Keep clear breathing room beneath the collapsible floating top bar on all 3 themes.
    val topBarClearance = when (tokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> contentPadding.calculateTopPadding() + 58.dp
        DesignTheme.MATERIAL_3 -> contentPadding.calculateTopPadding() + 56.dp
        DesignTheme.BASIC -> contentPadding.calculateTopPadding() + 54.dp
    }

    PullToRefreshBox(
        isRefreshing = refreshing || personalMixesState.loading,
        onRefresh = {
            onLoadMixes(true)
            onRefresh()
        },
        modifier = modifier.fillMaxSize(),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = topBarClearance,
                bottom = contentPadding.calculateBottomPadding() + 44.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "mix_header_row", contentType = "mix_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        if (showHeader) {
                            Text(
                                text = mixStrings.title,
                                style = headingStyle,
                                color = if (tokens.designTheme == DesignTheme.CRIMSON_RELIQUARY) {
                                    tokens.onSurfacePrimary
                                } else {
                                    scheme.onBackground
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = mixStrings.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.onSurfaceSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        } else {
                            Text(
                                text = mixStrings.subtitle,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = tokens.onSurfacePrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    MixHeaderIconChip(
                        icon = SonataIcons.Settings,
                        contentDescription = mixStrings.privacySettings,
                        onClick = { showPrivacySheet = true },
                    )
                }
            }

            if (personalMixesState.mixes.isNotEmpty() && !personalMixesState.mixes.first().isPersonalized) {
                item(key = "mix_cold_start_banner", contentType = "mix_banner") {
                    MixColdStartCard(
                        title = mixStrings.coldStartTitle,
                        body = mixStrings.coldStartBody,
                        modifier = Modifier.padding(horizontal = PAGE_GUTTER),
                    )
                }
            }

            if (personalMixesState.mixes.isEmpty() && !personalMixesState.loading) {
                item(key = "mix_empty_state", contentType = "mix_empty") {
                    MixEmptyCard(
                        title = mixStrings.emptyMixesTitle,
                        body = mixStrings.emptyMixesBody,
                        modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 20.dp),
                    )
                }
            } else {
                itemsIndexed(
                    items = mixRows,
                    key = { rowIdx, row -> "mix_row_${rowIdx}_${row.first().id}" },
                    contentType = { _, _ -> "mix_grid_row" },
                ) { _, row ->
                    val context = LocalContext.current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        row.forEach { mix ->
                            PersonalMixGridCard(
                                mix = mix,
                                appLanguage = appLanguage,
                                context = context,
                                strings = mixStrings,
                                isSaving = personalMixesState.savingMixId == mix.id,
                                isSaved = mix.id in personalMixesState.savedMixIds,
                                onOpen = { setActiveMixId(mix.id) },
                                onSave = { onSaveMixToLibrary(mix) },
                                onPlayNow = { onPlayMixNow(mix) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat((columns - row.size).coerceAtLeast(0)) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MixHeaderIconChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val fill = when (tokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> tokens.eclipseCard
        DesignTheme.MATERIAL_3 -> scheme.surfaceContainerHigh
        DesignTheme.BASIC -> if (tokens.isDark) Color(0xFF1C1C20) else Color(0xFFF0F0F4)
    }
    Box(
        modifier = modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(fill)
            .border(0.75.dp, tokens.cardStroke.copy(alpha = 0.65f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tokens.onSurfacePrimary,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun MixColdStartCard(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val shape = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(18.dp)
        DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(12.dp)
        DesignTheme.BASIC -> RoundedCornerShape(14.dp)
    }
    val fill = when (tokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> tokens.eclipseCard
        DesignTheme.MATERIAL_3 -> scheme.surfaceContainerHigh
        DesignTheme.BASIC -> if (tokens.isDark) Color(0xFF18181C) else Color(0xFFF3F3F7)
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(fill)
            .border(0.75.dp, tokens.cardStroke.copy(alpha = 0.6f), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontFamily = if (tokens.designTheme == DesignTheme.CRIMSON_RELIQUARY) FontFamily.Serif else FontFamily.Default,
                fontWeight = FontWeight.Bold,
            ),
            color = tokens.onSurfacePrimary,
        )
        Text(
            text = body,
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onSurfaceSecondary,
        )
    }
}

@Composable
private fun MixEmptyCard(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = SonataIcons.MusicNote,
            contentDescription = null,
            tint = tokens.onSurfaceSecondary.copy(alpha = 0.6f),
            modifier = Modifier.size(38.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = tokens.onSurfacePrimary,
        )
        Text(
            text = body,
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onSurfaceSecondary,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun PersonalMixGridCard(
    mix: AndroidPersonalMix,
    appLanguage: AppLanguage,
    context: android.content.Context,
    strings: MixUiStrings,
    isSaving: Boolean,
    isSaved: Boolean,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onPlayNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val isBasic = tokens.designTheme == DesignTheme.BASIC
    val isCrimson = tokens.designTheme == DesignTheme.CRIMSON_RELIQUARY
    val cardShape = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(20.dp)
        DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(12.dp)
        DesignTheme.BASIC -> RoundedCornerShape(14.dp)
    }
    val artShape = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(14.dp)
        DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(9.dp)
        DesignTheme.BASIC -> RoundedCornerShape(13.dp)
    }
    val title = remember(mix, strings) { localizePersonalMixTitle(mix, strings) }
    val coverRes = remember(mix.id, mix.kind, appLanguage) {
        resolveMixCoverDrawableRes(mix, appLanguage)
    }
    val coverRequest = remember(context, coverRes) {
        buildMixCoverRequest(context, coverRes, targetPx = 512)
    }
    val titleStyle = when (tokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> MaterialTheme.typography.titleMedium.copy(
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.5.sp,
        )
        else -> MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
        )
    }
    val playBg = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.primary
        DesignTheme.CRIMSON_RELIQUARY -> tokens.petalLavender
        DesignTheme.BASIC -> Color.White.copy(alpha = 0.94f)
    }
    val playFg = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.onPrimary
        DesignTheme.CRIMSON_RELIQUARY -> contrastingForegroundFor(playBg)
        DesignTheme.BASIC -> Color(0xFF101012)
    }

    val cardModifier = when (tokens.designTheme) {
        DesignTheme.BASIC -> modifier
            .clip(cardShape)
            .clickable(onClick = onOpen)
        DesignTheme.CRIMSON_RELIQUARY -> modifier
            .clip(cardShape)
            .background(tokens.eclipseCard)
            .border(0.75.dp, tokens.cardStroke.copy(alpha = 0.65f), cardShape)
            .clickable(onClick = onOpen)
            .padding(10.dp)
        DesignTheme.MATERIAL_3 -> modifier
            .clip(cardShape)
            .background(scheme.surfaceContainerLow)
            .clickable(onClick = onOpen)
            .padding(10.dp)
    }

    Column(
        modifier = cardModifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(artShape)
                .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.25f), artShape),
        ) {
            AsyncImage(
                model = coverRequest,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.62f to Color.Transparent,
                            1f to Color.Black.copy(alpha = 0.34f),
                        ),
                    ),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(9.dp)
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(playBg)
                    .clickable(onClick = onPlayNow),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.Play,
                    contentDescription = strings.playNow,
                    tint = playFg,
                    modifier = Modifier.size(17.dp),
                )
            }
        }
        Column(
            modifier = Modifier.padding(horizontal = if (isBasic) 2.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = titleStyle,
                color = tokens.onSurfacePrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = localizePersonalMixSubtitle(mix, strings),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onSurfaceSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (isBasic) 2.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = strings.trackCount(mix.tracks.size),
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onSurfaceSecondary.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val saveFill = when {
                isSaved -> tokens.petalLavender.copy(alpha = 0.20f)
                isCrimson -> tokens.eclipseSurface
                isBasic -> if (tokens.isDark) Color(0xFF1D1D22) else Color(0xFFECECF1)
                else -> scheme.surfaceContainerHigh
            }
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(saveFill)
                    .border(
                        0.75.dp,
                        if (isSaved) tokens.petalLavender.copy(alpha = 0.6f)
                        else tokens.cardStroke.copy(alpha = 0.45f),
                        CircleShape,
                    )
                    .clickable(enabled = !isSaving && !isSaved, onClick = onSave),
                contentAlignment = Alignment.Center,
            ) {
                if (isSaving) {
                    CircularProgressIndicator(
                        strokeWidth = 1.6.dp,
                        color = tokens.petalLavender,
                        modifier = Modifier.size(13.dp),
                    )
                } else {
                    Icon(
                        imageVector = if (isSaved) SonataIcons.Check else SonataIcons.Add,
                        contentDescription = if (isSaved) strings.savedToLibrary else strings.saveToLibrary,
                        tint = if (isSaved) tokens.petalLavender else tokens.onSurfacePrimary,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }
}

/**
 * Sonata Playlist-style Mix Detail screen:
 * - Full-bleed edge-to-edge Motion Art / 2K cover when [fullScreenCoverArt] is enabled
 * - Centered framed editorial cover sleeve when [fullScreenCoverArt] is disabled
 * - Floating glass Back + Refresh + Save top overlay controls
 * - Centered title, artist subtitle, Play / Add to Queue / Save to Library actions, and tracklist
 */
@Composable
internal fun PersonalMixPlaylistDetailScreen(
    mix: AndroidPersonalMix,
    activeTrackId: String?,
    appLanguage: AppLanguage,
    strings: MixUiStrings,
    contentPadding: PaddingValues,
    fullScreenCoverArt: Boolean,
    animatedArtwork: Boolean,
    isRefreshing: Boolean,
    isSaving: Boolean,
    isSaved: Boolean,
    onBack: () -> Unit,
    onEnqueue: () -> Unit,
    onPlayNow: () -> Unit,
    onSave: () -> Unit,
    onRefreshMix: () -> Unit,
    onPlayTrack: (AndroidTrack) -> Unit,
    onExclude: (String, String, String) -> Unit,
    modifier: Modifier = Modifier,
    backdrop: LayerBackdrop? = null,
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val config = LocalConfiguration.current
    val isLandscape = config.screenWidthDp > config.screenHeightDp
    val safeTop = rememberSafeTopInset()
    val detailListState = rememberLazyListState()
    TrackScrollActivity(detailListState)
    val effectiveBackdrop = backdrop ?: rememberLayerBackdrop()

    val title = remember(mix, strings) { localizePersonalMixTitle(mix, strings) }
    val (tintA, tintB) = remember(mix.id, mix.kind) { resolveMixTintColors(mix) }

    val baseBg = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.background
        else -> tokens.eclipseBase
    }
    // Single seam color shared by the hero bottom dissolve AND the lower controls wash so
    // the video/cover transitions smoothly with zero sharp edge or black band while static or scrolling.
    val heroSeamColor = remember(tintA, tintB, baseBg, tokens.isDark, tokens.designTheme) {
        val blendedTint = lerp(tintA, tintB, 0.35f)
        if (tokens.isDark) {
            lerp(blendedTint, baseBg, if (tokens.designTheme == DesignTheme.BASIC) 0.68f else 0.58f)
        } else {
            lerp(blendedTint, baseBg, 0.88f)
        }
    }
    val heroMeltBrush = remember(heroSeamColor) {
        Brush.verticalGradient(
            0.00f to heroSeamColor.copy(alpha = 0f),
            0.18f to heroSeamColor.copy(alpha = 0.06f),
            0.38f to heroSeamColor.copy(alpha = 0.28f),
            0.56f to heroSeamColor.copy(alpha = 0.62f),
            0.74f to heroSeamColor.copy(alpha = 0.90f),
            0.88f to heroSeamColor.copy(alpha = 0.985f),
            1.00f to heroSeamColor,
        )
    }
    val lowerFadeBrush = remember(heroSeamColor, baseBg) {
        Brush.verticalGradient(
            0.00f to heroSeamColor,
            0.65f to lerp(heroSeamColor, baseBg, 0.65f),
            1.00f to baseBg,
        )
    }

    val titleStyle = when (tokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> MaterialTheme.typography.headlineMedium.copy(
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Bold,
            fontSize = 27.sp,
            lineHeight = 32.sp,
        )
        DesignTheme.MATERIAL_3 -> MaterialTheme.typography.headlineMedium.copy(
            fontWeight = FontWeight.ExtraBold,
            fontSize = 26.sp,
        )
        DesignTheme.BASIC -> MaterialTheme.typography.headlineMedium.copy(
            fontWeight = FontWeight.ExtraBold,
            fontSize = 26.sp,
            letterSpacing = (-0.4).sp,
        )
    }
    val primaryFill = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.primary
        DesignTheme.CRIMSON_RELIQUARY -> tokens.petalLavender
        DesignTheme.BASIC -> if (tokens.isDark) Color.White else Color(0xFF111114)
    }
    val primaryContent = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.onPrimary
        DesignTheme.CRIMSON_RELIQUARY -> tokens.eclipseBase
        DesignTheme.BASIC -> if (tokens.isDark) Color(0xFF101012) else Color.White
    }
    val secondaryFill = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.surfaceContainerHigh
        DesignTheme.CRIMSON_RELIQUARY -> tokens.eclipseCard
        DesignTheme.BASIC -> if (tokens.isDark) Color.White.copy(alpha = 0.11f) else Color.Black.copy(alpha = 0.07f)
    }

    val bleedHeight = if (isLandscape) {
        (config.screenHeightDp * 0.52f).coerceIn(240f, 360f).dp
    } else {
        (config.screenWidthDp * 1.06f).coerceIn(370f, 520f).dp
    }
    val sleeveSize = if (isLandscape) {
        (config.screenHeightDp * 0.36f).coerceIn(170f, 230f).dp
    } else {
        (config.screenWidthDp * 0.66f).coerceIn(220f, 286.dp.value).dp
    }
    val sleeveShape = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(24.dp)
        DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(14.dp)
        DesignTheme.BASIC -> RoundedCornerShape(16.dp)
    }

    Box(
        modifier = modifier
            .fillMaxSize(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(effectiveBackdrop)
                .background(baseBg),
        ) {
        LazyColumn(
            state = detailListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = 0.dp,
                bottom = contentPadding.calculateBottomPadding() + 44.dp,
            ),
        ) {
            item(key = "mix_playlist_hero", contentType = "mix_hero") {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (fullScreenCoverArt) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(bleedHeight + safeTop),
                        ) {
                            MixMotionArtworkSurface(
                                mix = mix,
                                appLanguage = appLanguage,
                                contentDescription = title,
                                playMotion = animatedArtwork,
                                modifier = Modifier.fillMaxSize(),
                            )
                            // Top dark scrim for status bar + floating Liquid Glass pills legibility
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(safeTop + 76.dp)
                                    .align(Alignment.TopCenter)
                                    .background(
                                        smoothScrimBrush(
                                            from = Color.Black.copy(alpha = 0.48f),
                                            to = Color.Black.copy(alpha = 0f),
                                        ),
                                    ),
                            )
                            // Tall silky-smooth multi-stop gradient dissolve into heroSeamColor
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .fillMaxHeight(0.76f)
                                    .align(Alignment.BottomCenter)
                                    .background(heroMeltBrush),
                            )
                            // Centered Editorial Header overlapping the faded lower region
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .align(Alignment.BottomCenter)
                                    .padding(horizontal = PAGE_GUTTER, vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = strings.personalMixEyebrow,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 1.6.sp,
                                    ),
                                    color = tokens.petalLavender,
                                    maxLines = 1,
                                )
                                Text(
                                    text = title,
                                    style = titleStyle,
                                    color = tokens.onSurfacePrimary,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val localizedSubtitle = remember(mix.subtitle, mix.kind, mix.tracks.size, strings) {
                                    localizePersonalMixSubtitle(mix, strings)
                                }
                                if (localizedSubtitle.isNotBlank()) {
                                    Text(
                                        text = localizedSubtitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = tokens.onSurfaceSecondary,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = strings.trackCount(mix.tracks.size),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = tokens.onSurfaceSecondary.copy(alpha = 0.85f),
                                    textAlign = TextAlign.Center,
                                )
                                if (mix.usedClapCount > 0u || mix.usedListeningEvents > 0u) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (mix.usedClapCount > 0u) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .background(tokens.petalLavender.copy(alpha = 0.16f))
                                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                                            ) {
                                                Text(
                                                    text = strings.clapBadgeLabel,
                                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                                    color = tokens.petalLavender,
                                                )
                                            }
                                        }
                                        if (mix.usedListeningEvents > 0u) {
                                            Text(
                                                text = strings.listeningEventsBadge(mix.usedListeningEvents.toInt()),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = tokens.onSurfaceSecondary.copy(alpha = 0.78f),
                                            )
                                        }
                                    }
                                }
                                if (mix.skippedMissingCount > 0u) {
                                    Text(
                                        text = strings.skippedMissingNotice(mix.skippedMissingCount.toInt()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tokens.petalLavender,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(heroSeamColor),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Spacer(Modifier.height(safeTop + 68.dp))
                            Box(
                                modifier = Modifier
                                    .size(sleeveSize)
                                    .shadow(elevation = 12.dp, shape = sleeveShape, clip = true)
                                    .border(0.75.dp, tokens.cardStroke.copy(alpha = 0.55f), sleeveShape),
                            ) {
                                MixMotionArtworkSurface(
                                    mix = mix,
                                    appLanguage = appLanguage,
                                    contentDescription = title,
                                    playMotion = animatedArtwork,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            Spacer(Modifier.height(20.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = strings.personalMixEyebrow,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 1.6.sp,
                                    ),
                                    color = tokens.petalLavender,
                                    maxLines = 1,
                                )
                                Text(
                                    text = title,
                                    style = titleStyle,
                                    color = tokens.onSurfacePrimary,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val localizedSubtitle = remember(mix.subtitle, mix.kind, mix.tracks.size, strings) {
                                    localizePersonalMixSubtitle(mix, strings)
                                }
                                if (localizedSubtitle.isNotBlank()) {
                                    Text(
                                        text = localizedSubtitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = tokens.onSurfaceSecondary,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = strings.trackCount(mix.tracks.size),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = tokens.onSurfaceSecondary.copy(alpha = 0.8f),
                                    textAlign = TextAlign.Center,
                                )
                                if (mix.usedClapCount > 0u || mix.usedListeningEvents > 0u) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (mix.usedClapCount > 0u) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .background(tokens.petalLavender.copy(alpha = 0.16f))
                                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                                            ) {
                                                Text(
                                                    text = strings.clapBadgeLabel,
                                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                                    color = tokens.petalLavender,
                                                )
                                            }
                                        }
                                        if (mix.usedListeningEvents > 0u) {
                                            Text(
                                                text = strings.listeningEventsBadge(mix.usedListeningEvents.toInt()),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = tokens.onSurfaceSecondary.copy(alpha = 0.78f),
                                            )
                                        }
                                    }
                                }
                                if (mix.skippedMissingCount > 0u) {
                                    Text(
                                        text = strings.skippedMissingNotice(mix.skippedMissingCount.toInt()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tokens.petalLavender,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                        }
                    }

                    // Seamless continuation from heroSeamColor into baseBg behind action controls
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(lowerFadeBrush)
                            .padding(top = 6.dp),
                    ) {

                    // Playlist Action Controls Row (Play Now + Add to Queue + Save to Library)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(CircleShape)
                                    .background(primaryFill)
                                    .clickable(onClick = onPlayNow),
                                contentAlignment = Alignment.Center,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                    modifier = Modifier.padding(horizontal = 14.dp),
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Play,
                                        contentDescription = null,
                                        tint = primaryContent,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = strings.playNow,
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                        color = primaryContent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(CircleShape)
                                    .background(secondaryFill)
                                    .border(0.75.dp, tokens.cardStroke.copy(alpha = 0.45f), CircleShape)
                                    .clickable(onClick = onEnqueue),
                                contentAlignment = Alignment.Center,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                    modifier = Modifier.padding(horizontal = 14.dp),
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Queue,
                                        contentDescription = null,
                                        tint = tokens.onSurfacePrimary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = strings.addToQueue,
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                        color = tokens.onSurfacePrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        // Save to Library + automatic active platform account sync pill
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isSaved) tokens.petalLavender.copy(alpha = 0.18f) else secondaryFill,
                                )
                                .border(
                                    0.75.dp,
                                    if (isSaved) tokens.petalLavender.copy(alpha = 0.6f)
                                    else tokens.cardStroke.copy(alpha = 0.45f),
                                    CircleShape,
                                )
                                .clickable(enabled = !isSaving && !isSaved, onClick = onSave),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isSaving || isRefreshing) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    color = tokens.petalLavender,
                                    modifier = Modifier.size(16.dp),
                                )
                            } else {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = if (isSaved) SonataIcons.Check else SonataIcons.Add,
                                        contentDescription = null,
                                        tint = if (isSaved) tokens.petalLavender else tokens.onSurfacePrimary,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    Text(
                                        text = if (isSaved) strings.savedToLibrary else strings.saveToLibrary,
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (isSaved) tokens.petalLavender else tokens.onSurfacePrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = PAGE_GUTTER),
                        color = tokens.cardStroke.copy(alpha = 0.35f),
                    )
                    Spacer(Modifier.height(6.dp))
                    }
                }
            }

            itemsIndexed(
                items = mix.tracks,
                key = { idx, mt -> "mix_tr_${mix.id}_${idx}_${mt.track.id}" },
                contentType = { _, _ -> "mix_track_row" },
            ) { idx, mt ->
                PersonalMixTrackRow(
                    mixTrack = mt,
                    isCurrent = activeTrackId != null && activeTrackId == mt.track.id,
                    showDivider = idx < mix.tracks.lastIndex && tokens.designTheme != DesignTheme.MATERIAL_3,
                    strings = strings,
                    onPlay = { onPlayTrack(mt.track) },
                    onExcludeTrack = {
                        val key = mt.track.id.lowercase()
                        onExclude("track", key, "${mt.track.title} — ${mt.track.artist}")
                    },
                    onExcludeArtist = {
                        onExclude("artist", mt.track.artist.lowercase(), mt.track.artist)
                    },
                )
            }
        }
        }

        // Floating Liquid Glass playlist navigation bar (sibling OUTSIDE effectiveBackdrop — exact Home bottom-bar glass!)
        CompositionLocalProvider(
            LocalAppBackdrop provides effectiveBackdrop,
            LocalGlassDarkSurface provides fullScreenCoverArt,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(top = safeTop + 10.dp)
                    .padding(horizontal = PAGE_GUTTER),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val pillFallback = if (fullScreenCoverArt) {
                    Color.Black.copy(alpha = 0.44f)
                } else {
                    tokens.eclipseSurface.copy(alpha = 0.90f)
                }
                val pillInk = if (fullScreenCoverArt) Color.White else tokens.onSurfacePrimary

                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = pillFallback)
                        .clip(CircleShape)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.ChevronLeft,
                        contentDescription = strings.close,
                        tint = pillInk,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = pillFallback)
                            .clip(CircleShape)
                            .clickable(enabled = !isRefreshing, onClick = onRefreshMix),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isRefreshing) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = pillInk,
                                modifier = Modifier.size(16.dp),
                            )
                        } else {
                            Icon(
                                imageVector = SonataIcons.Repeat,
                                contentDescription = strings.refreshMix,
                                tint = pillInk,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = pillFallback)
                            .clip(CircleShape)
                            .clickable(enabled = !isSaving && !isSaved, onClick = onSave),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isSaving) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = tokens.petalLavender,
                                modifier = Modifier.size(16.dp),
                            )
                        } else {
                            Icon(
                                imageVector = if (isSaved) SonataIcons.Check else SonataIcons.Add,
                                contentDescription = if (isSaved) strings.savedToLibrary else strings.saveToLibrary,
                                tint = if (isSaved) tokens.petalLavender else pillInk,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PersonalMixTrackRow(
    mixTrack: AndroidMixTrack,
    isCurrent: Boolean,
    showDivider: Boolean,
    strings: MixUiStrings,
    onPlay: () -> Unit,
    onExcludeTrack: () -> Unit,
    onExcludeArtist: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val track = mixTrack.track
    val artUrl by remember(track.id, track.thumbnailUrl) {
        derivedStateOf {
            @Suppress("UNUSED_VARIABLE")
            val rev = dev.sonata.android.data.SonataThumbnailInterceptor.resolvedCoverRevision.intValue
            dev.sonata.android.data.SonataThumbnailInterceptor.resolvedOverrideFor(track.thumbnailUrl, track.id)
                ?.artworkAt(ROW_ART_PX)
                ?: track.effectiveArtworkAt(ROW_ART_PX)
        }
    }
    val artReq = rememberArtworkRequest(artUrl, 192, 192)
    val reasonText = remember(mixTrack.reason, strings) { localizeMixReason(mixTrack.reason, strings) }
    var menuOpen by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onPlay)
                .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(50.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(tokens.eclipseCard),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(20.dp),
                )
                if (artReq != null) {
                    AsyncImage(
                        model = artReq,
                        contentDescription = track.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (isCurrent) tokens.petalLavender else tokens.onSurfacePrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = reasonText,
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.petalLavender.copy(alpha = 0.82f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            dev.sonata.android.ui.TrackRowLikeButton(
                trackId = track.id,
                likedTint = if (tokens.isBasic) dev.sonata.android.ui.sonataThemeAccent() else tokens.petalLavender,
                unlikedTint = tokens.onSurfaceSecondary.copy(alpha = 0.72f),
                buttonSize = 36.dp,
                iconSize = 18.dp,
            )
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        imageVector = SonataIcons.MoreVert,
                        contentDescription = strings.excludeTrack,
                        tint = tokens.onSurfaceSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = tokens.eclipseSurface,
                ) {
                    DropdownMenuItem(
                        text = { Text(strings.excludeTrack, color = tokens.onSurfacePrimary) },
                        onClick = {
                            menuOpen = false
                            onExcludeTrack()
                        },
                    )
                    if (track.artist.isNotBlank()) {
                        DropdownMenuItem(
                            text = { Text(strings.excludeArtist, color = tokens.onSurfacePrimary) },
                            onClick = {
                                menuOpen = false
                                onExcludeArtist()
                            },
                        )
                    }
                }
            }
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = PAGE_GUTTER + 62.dp, end = PAGE_GUTTER),
                color = tokens.cardStroke.copy(alpha = 0.28f),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MixPrivacyBottomSheet(
    strings: MixUiStrings,
    historyPaused: Boolean,
    exclusions: List<AndroidMixExclusion>,
    onTogglePaused: (Boolean) -> Unit,
    onResetHistory: () -> Unit,
    onRemoveExclusion: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.eclipseSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PAGE_GUTTER)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = strings.privacySettings,
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = tokens.onSurfacePrimary,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = strings.pauseHistory,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.onSurfacePrimary,
                    )
                    Text(
                        text = strings.pauseHistoryDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.onSurfaceSecondary,
                    )
                }
                Switch(checked = historyPaused, onCheckedChange = onTogglePaused)
            }
            HorizontalDivider(color = tokens.cardStroke.copy(alpha = 0.4f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        onResetHistory()
                        onDismiss()
                    }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.resetHistory,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.destructive,
                    )
                    Text(
                        text = strings.resetHistoryDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.onSurfaceSecondary,
                    )
                }
                Icon(
                    imageVector = SonataIcons.Close,
                    contentDescription = strings.resetHistory,
                    tint = tokens.destructive,
                )
            }
            HorizontalDivider(color = tokens.cardStroke.copy(alpha = 0.4f))
            Text(
                text = strings.excludedItemsTitle,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = tokens.onSurfacePrimary,
            )
            if (exclusions.isEmpty()) {
                Text(
                    text = strings.excludedItemsEmpty,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceSecondary,
                )
            } else {
                exclusions.take(12).forEach { ex ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = ex.displayLabel.ifBlank { ex.key },
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onSurfacePrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Text(
                            text = strings.restoreItem,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = tokens.petalLavender,
                            modifier = Modifier
                                .clickable { onRemoveExclusion(ex.scope, ex.key) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}
