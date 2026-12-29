/*
 * Crimson Reliquary shared chrome, top bar, and editorial row primitives.
 *
 * Designed with gothic velvet surfaces, crimson-tinted Liquid Glass on floating
 * top chrome, and antique filigree hairline section dividers.
 */
package dev.sonata.android.ui.themes.crimson

import android.content.Intent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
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
import dev.sonata.android.ui.theme.sonataSpecularRim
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
    val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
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
                        .size(48.dp)
                        .adaptiveLiquidGlass(
                            shape = CircleShape,
                            fallbackColor = tokens.eclipseSurface.copy(alpha = 0.92f),
                        )
                        .then(
                            if (glassOn) {
                                Modifier.sonataSpecularRim(
                                    shape = CircleShape,
                                    strokeWidth = 0.5.dp,
                                    accentGlow = tokens.isDark,
                                )
                            } else {
                                Modifier.border(0.5.dp, tokens.cardStroke.copy(alpha = 0.72f), CircleShape)
                            },
                        )
                        .clip(CircleShape)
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
                        .height(48.dp)
                        .adaptiveLiquidGlass(
                            shape = CrimsonSearchPillShape,
                            fallbackColor = tokens.eclipseCard,
                        )
                        .then(
                            if (glassOn) {
                                Modifier.sonataSpecularRim(
                                    shape = CrimsonSearchPillShape,
                                    strokeWidth = 0.5.dp,
                                    accentGlow = tokens.isDark,
                                )
                            } else {
                                Modifier.border(0.5.dp, tokens.cardStroke.copy(alpha = 0.72f), CrimsonSearchPillShape)
                            },
                        ),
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
                        .size(48.dp)
                        .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tokens.eclipseSurface)
                        .then(
                            if (glassOn) {
                                Modifier.sonataSpecularRim(
                                    shape = CircleShape,
                                    strokeWidth = 0.5.dp,
                                    accentGlow = tokens.isDark,
                                )
                            } else {
                                Modifier.border(0.5.dp, tokens.cardStroke.copy(alpha = 0.72f), CircleShape)
                            },
                        )
                        .clip(CircleShape)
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
                        .size(48.dp)
                        .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tokens.eclipseSurface)
                        .then(
                            if (glassOn) {
                                Modifier.sonataSpecularRim(
                                    shape = CircleShape,
                                    strokeWidth = 0.5.dp,
                                    accentGlow = tokens.isDark,
                                )
                            } else {
                                Modifier.border(0.5.dp, tokens.cardStroke.copy(alpha = 0.72f), CircleShape)
                            },
                        )
                        .clip(CircleShape)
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
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .border(0.5.dp, tokens.petalLavender.copy(alpha = 0.55f), CircleShape),
                )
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
                        width = if (isCurrent) 1.dp else 0.5.dp,
                        color = if (isCurrent) tokens.petalLavender else tokens.cardStroke.copy(alpha = 0.72f),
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
                    buttonSize = 48.dp,
                    iconSize = 18.dp,
                )
            }
            Box(
                modifier = Modifier
                    .size(48.dp)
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
