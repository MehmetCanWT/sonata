/*
 * Crimson Reliquary shared chrome, navigation bar, mini-player, and editorial row primitives.
 *
 * Designed from the ground up with gothic velvet surfaces, crimson-tinted Liquid Glass
 * on floating bars, wide-tracked SONATA masthead, and hairline section dividers.
 */
package dev.sonata.android.ui.themes.crimson

import android.content.Intent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.AndroidTab
import dev.sonata.android.AvatarCircleContent
import dev.sonata.android.DetailShareIcon
import dev.sonata.android.LocalLiquidGlassEnabled
import dev.sonata.android.LocalReduceDynamicBlur
import dev.sonata.android.ui.theme.SonataRadioWavesIcon
import dev.sonata.android.adaptiveLiquidGlass
import dev.sonata.android.buildShareUrlForCollection
import dev.sonata.android.isGlassSupported
import dev.sonata.android.ui.LocalSearchFieldOnSurface
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SearchField
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataSectionDivider
import dev.sonata.android.ui.SonataThemeHeaderLogo
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.contrastingForegroundFor
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.localizeMoodTitle
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.viewmodel.AppNavigationUiState
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidTrack
import kotlin.math.roundToInt

internal val CrimsonCardShape = RoundedCornerShape(12.dp)
internal val CrimsonHeroShape = RoundedCornerShape(14.dp)
internal val CrimsonMiniPlayerShape = RoundedCornerShape(16.dp)
internal val CrimsonNavShape = RoundedCornerShape(22.dp)
internal val CrimsonSearchPillShape = RoundedCornerShape(14.dp)

@Composable
internal fun CrimsonTopChrome(
    navigationState: AppNavigationUiState,
    collectionBrowseId: String?,
    collectionTitle: String?,
    moodCategoryTitle: String?,
    query: String,
    signedIn: Boolean,
    accountProfile: AndroidAccountProfile?,
    showAllMoods: Boolean,
    showListeningHistory: Boolean,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
    onShareCollectionClick: (() -> Unit)?,
    onHistoryClick: () -> Unit,
    onAvatarClick: () -> Unit,
    modifier: Modifier = Modifier,
    scrollCollapseProvider: () -> Float = { 0f },
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val safeTop = rememberSafeTopInset() + 6.dp
    val showBack = collectionTitle != null || moodCategoryTitle != null || showAllMoods || showListeningHistory
    val showSearch = navigationState.activeTab == AndroidTab.Search && !showBack
    val collapsible = !showBack && !showSearch
    val isInteractive by remember(collapsible, scrollCollapseProvider) {
        derivedStateOf { !collapsible || scrollCollapseProvider() < 0.65f }
    }
    val collapseShiftPx = with(LocalDensity.current) { 56.dp.toPx() }
    val collapseModifier = if (collapsible) {
        Modifier.graphicsLayer {
            val p = scrollCollapseProvider().coerceIn(0f, 1f)
            alpha = (1f - p * 1.15f).coerceIn(0f, 1f)
            translationY = -collapseShiftPx * p
        }
    } else {
        Modifier
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(collapseModifier)
            .padding(top = safeTop),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .padding(horizontal = PAGE_GUTTER),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (showBack) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .adaptiveLiquidGlass(
                            shape = CircleShape,
                            fallbackColor = tokens.eclipseSurface.copy(alpha = 0.92f),
                        )
                        .clip(CircleShape)
                        .border(0.75.dp, tokens.cardStroke, CircleShape)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onBack()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.ChevronLeft,
                        contentDescription = strings.back,
                        tint = tokens.onSurfacePrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            if (showSearch) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .adaptiveLiquidGlass(
                            shape = CrimsonSearchPillShape,
                            fallbackColor = tokens.eclipseCard,
                        )
                        .border(0.75.dp, tokens.cardStroke, CrimsonSearchPillShape),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    CompositionLocalProvider(LocalSearchFieldOnSurface provides true) {
                        SearchField(
                            query = query,
                            onQueryChange = onQueryChange,
                            onSubmit = onSearchSubmit,
                            placeholder = strings.searchPlaceholder,
                        )
                    }
                }
            } else {
                val heading = when {
                    collectionTitle != null -> ""
                    moodCategoryTitle != null -> localizeMoodTitle(moodCategoryTitle, strings)
                    showAllMoods -> strings.allMoodsAndGenres
                    showListeningHistory -> strings.listeningHistory
                    else -> null
                }
                if (heading != null) {
                    Text(
                        text = heading,
                        style = MaterialTheme.typography.titleLarge,
                        color = tokens.onSurfacePrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    SonataThemeHeaderLogo(size = 32.dp)
                    Spacer(Modifier.weight(1f))
                }
            }

            // Right utility icons (Share when in collection, History + Avatar otherwise)
            if (collectionTitle != null && showBack) {
                val shareChooserTitle = strings.share
                val onShareClick = {
                    if (onShareCollectionClick != null) {
                        onShareCollectionClick()
                    } else {
                        val id = collectionBrowseId.orEmpty()
                        val url = buildShareUrlForCollection(id, collectionTitle)
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, collectionTitle)
                            putExtra(Intent.EXTRA_TEXT, url)
                        }
                        context.startActivity(Intent.createChooser(sendIntent, shareChooserTitle))
                    }
                }
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tokens.eclipseSurface)
                        .clip(CircleShape)
                        .border(0.75.dp, tokens.cardStroke, CircleShape)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onShareClick()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DetailShareIcon,
                        contentDescription = strings.share,
                        tint = tokens.onSurfacePrimary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else if (!showListeningHistory) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tokens.eclipseSurface)
                        .clip(CircleShape)
                        .border(0.75.dp, tokens.cardStroke, CircleShape)
                        .clickable(enabled = isInteractive) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onHistoryClick()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.History,
                        contentDescription = strings.listeningHistory,
                        tint = tokens.onSurfacePrimary,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .border(1.dp, tokens.petalLavender.copy(alpha = 0.55f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                AvatarCircleContent(
                    profile = accountProfile,
                    signedIn = signedIn,
                    size = 38.dp,
                    enabled = isInteractive,
                    onClick = onAvatarClick,
                )
            }
        }

        if (!showBack && navigationState.activeTab == AndroidTab.Home) {
            SonataSectionDivider(alpha = 0.9f)
        }
    }
}

@Composable
internal fun CrimsonBottomChrome(
    selectedTab: AndroidTab,
    onTabSelected: (AndroidTab) -> Unit,
    activeTrack: AndroidTrack?,
    isPlaying: Boolean,
    isBuffering: Boolean,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onExpand: () -> Unit,
    personalOnlyMode: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
    val tabs = remember(personalOnlyMode, strings) {
        buildList {
            add(Triple(AndroidTab.Home, strings.tabHome, SonataIcons.Home))
            if (!personalOnlyMode) {
                add(Triple(AndroidTab.Explore, strings.tabExplore, SonataIcons.TabExplore))
            }
            add(Triple(AndroidTab.Radio, strings.tabRadio, SonataRadioWavesIcon))
            add(Triple(AndroidTab.Library, strings.tabLibrary, SonataIcons.TabLibrary))
            add(Triple(AndroidTab.Search, strings.tabSearch, SonataIcons.TabSearch))
        }
    }
    val effectiveTab = selectedTab

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp)
            .padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (activeTrack != null) {
            CrimsonMiniPlayer(
                track = activeTrack,
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                onPlayPause = onPlayPause,
                onNext = onNext,
                onPrevious = onPrevious,
                onExpand = onExpand,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (glassOn) {
                        Modifier.adaptiveLiquidGlass(
                            shape = CrimsonNavShape,
                            fallbackColor = tokens.eclipseSurface,
                        )
                    } else {
                        Modifier
                            .clip(CrimsonNavShape)
                            .background(tokens.eclipseSurface.copy(alpha = 0.90f))
                            .border(0.75.dp, tokens.cardStroke, CrimsonNavShape)
                    },
                )
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { (tab, label, icon) ->
                val selected = tab == effectiveTab
                val itemTint by animateColorAsState(
                    targetValue = if (selected) tokens.petalLavender else tokens.onSurfaceSecondary.copy(alpha = 0.36f),
                    animationSpec = tween(180),
                    label = "crimsonNavTint",
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onTabSelected(tab) }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = itemTint,
                        modifier = Modifier
                            .size(22.dp)
                            .graphicsLayer {
                                val s = if (selected) 1.08f else 1f
                                scaleX = s
                                scaleY = s
                            },
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 11.sp,
                        ),
                        color = itemTint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun CrimsonMiniPlayer(
    track: AndroidTrack,
    isPlaying: Boolean,
    isBuffering: Boolean,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current
    val artUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
    val artReq = rememberArtworkRequest(artUrl, 160, 160)
    var horizDrag by remember { mutableFloatStateOf(0f) }
    var vertDrag by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = modifier
            .height(60.dp)
            .adaptiveLiquidGlass(
                shape = CrimsonMiniPlayerShape,
                fallbackColor = tokens.eclipseCard.copy(alpha = 0.90f),
            )
            .border(0.85.dp, tokens.petalLavender.copy(alpha = 0.35f), CrimsonMiniPlayerShape)
            .clip(CrimsonMiniPlayerShape)
            .clickable(onClick = onExpand)
            .pointerInput(track.id) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { change, amount ->
                        change.consume()
                        horizDrag += amount
                    },
                    onDragEnd = {
                        when {
                            horizDrag < -90f -> onNext()
                            horizDrag > 90f -> onPrevious()
                        }
                        horizDrag = 0f
                    },
                    onDragCancel = { horizDrag = 0f },
                )
            }
            .pointerInput(track.id) {
                detectVerticalDragGestures(
                    onVerticalDrag = { change, amount ->
                        change.consume()
                        vertDrag += amount
                    },
                    onDragEnd = {
                        if (vertDrag < -75f) onExpand()
                        vertDrag = 0f
                    },
                    onDragCancel = { vertDrag = 0f },
                )
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(tokens.eclipseSurface)
                    .border(0.75.dp, tokens.cardStroke, RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (artReq != null) {
                    AsyncImage(
                        model = artReq,
                        contentDescription = track.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = SonataIcons.MusicNote,
                        contentDescription = null,
                        tint = tokens.onSurfaceSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    ),
                    color = tokens.onSurfacePrimary,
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
            }

            IconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onPrevious()
                },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = SonataIcons.SkipPrevious,
                    contentDescription = strings.previous,
                    tint = tokens.onSurfacePrimary,
                    modifier = Modifier.size(19.dp),
                )
            }

            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(tokens.petalLavender)
                    .border(0.75.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onPlayPause()
                    },
                contentAlignment = Alignment.Center,
            ) {
                val playIconTint = contrastingForegroundFor(tokens.petalLavender)
                if (isBuffering) {
                    CircularProgressIndicator(
                        color = playIconTint,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    Icon(
                        imageVector = if (isPlaying) SonataIcons.Pause else SonataIcons.Play,
                        contentDescription = if (isPlaying) strings.pause else strings.play,
                        tint = playIconTint,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            IconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onNext()
                },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = SonataIcons.SkipNext,
                    contentDescription = strings.next,
                    tint = tokens.onSurfacePrimary,
                    modifier = Modifier.size(19.dp),
                )
            }
        }

        // Subtle crimson bottom accent line
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .height(2.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            tokens.petalLavender.copy(alpha = 0.85f),
                            tokens.lunarMist.copy(alpha = 0.35f),
                            Color.Transparent,
                        ),
                    ),
                ),
        )
    }
}

@Composable
internal fun CrimsonSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val tokens = LocalLunariaColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium.copy(
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
            ),
            color = tokens.onSurfacePrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onClick != null) {
            if (!actionLabel.isNullOrBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.padding(start = 10.dp),
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.petalLavender,
                        maxLines = 1,
                    )
                    Icon(
                        imageVector = SonataIcons.ChevronRight,
                        contentDescription = null,
                        tint = tokens.petalLavender,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                Icon(
                    imageVector = SonataIcons.ChevronRight,
                    contentDescription = null,
                    tint = tokens.petalLavender,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CrimsonTrackRow(
    track: AndroidTrack,
    isCurrent: Boolean,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onOptions: (Rect?) -> Unit,
    onLongClick: ((Rect?) -> Unit)? = null,
    modifier: Modifier = Modifier,
    indexBadge: Int? = null,
    showDivider: Boolean = true,
    showLikeButton: Boolean = true,
) {
    val tokens = LocalLunariaColors.current
    val haptics = LocalHapticFeedback.current
    val rowBounds = rememberLayoutBoundsHolder()
    val artBounds = rememberLayoutBoundsHolder()
    val thumbUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
    val artReq = rememberArtworkRequest(thumbUrl, ROW_ART_PX, ROW_ART_PX)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .onGloballyPositioned { rowBounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { cb ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        cb(rowBounds.boundsInRoot())
                    }
                },
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 60.dp)
                .background(if (isCurrent) tokens.petalLavender.copy(alpha = 0.12f) else Color.Transparent)
                .padding(start = PAGE_GUTTER, end = 6.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (indexBadge != null) {
                Text(
                    text = indexBadge.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isCurrent) tokens.petalLavender else tokens.onSurfaceSecondary,
                    modifier = Modifier.width(22.dp),
                )
            }

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(tokens.eclipseCard)
                    .border(
                        width = if (isCurrent) 1.2.dp else 0.75.dp,
                        color = if (isCurrent) tokens.petalLavender else tokens.cardStroke,
                        shape = RoundedCornerShape(8.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (artReq != null) {
                    AsyncImage(
                        model = artReq,
                        contentDescription = track.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = SonataIcons.MusicNote,
                        contentDescription = null,
                        tint = tokens.onSurfaceSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                if (isCurrent && isPlaying) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(tokens.eclipseBase.copy(alpha = 0.48f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.GraphicEq,
                            contentDescription = null,
                            tint = tokens.petalLavender,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.sp,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                    ),
                    color = if (isCurrent) tokens.petalLavender else tokens.onSurfacePrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = buildString {
                    append(track.artist)
                    if (track.album.isNotBlank()) {
                        append("  •  ")
                        append(track.album)
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (showLikeButton) {
                dev.sonata.android.ui.TrackRowLikeButton(
                    trackId = track.id,
                    likedTint = tokens.petalLavender,
                    unlikedTint = tokens.onSurfaceSecondary.copy(alpha = 0.72f),
                    buttonSize = 36.dp,
                    iconSize = 18.dp,
                )
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .onGloballyPositioned { artBounds.coordinates = it }
                    .clip(CircleShape)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onOptions(artBounds.boundsInRoot())
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.MoreVert,
                    contentDescription = LocalSonataStrings.current.options,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = PAGE_GUTTER + 60.dp, end = PAGE_GUTTER)
                    .height(0.5.dp)
                    .background(tokens.cardStroke.copy(alpha = 0.65f)),
            )
        }
    }
}
