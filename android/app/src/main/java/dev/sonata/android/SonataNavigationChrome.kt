/*
 * Shared floating navigation bar, top chrome, and mini-player for Sonata Android.
 */
package dev.sonata.android

import android.content.Intent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.floatingtabbar.FloatingTabBar
import dev.sonata.android.floatingtabbar.FloatingTabBarDefaults
import dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection
import dev.sonata.android.ui.BAR_GUTTER
import dev.sonata.android.ui.MarqueeText
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SearchField
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataThemeHeaderLogo
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.theme.SonataRadioWavesIcon
import dev.sonata.android.ui.themes.crimson.CrimsonBottomChrome
import dev.sonata.android.ui.themes.crimson.CrimsonTopChrome
import dev.sonata.android.ui.themes.material3.Material3BottomChrome
import dev.sonata.android.ui.themes.material3.Material3TopChrome
import dev.sonata.android.viewmodel.AppNavigationUiState
import dev.sonata.android.ui.theme.SonataTabIconSize
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidTrack


internal val TopBarContentHeight = 52.dp
internal val NavBarLift = 10.dp
internal val InlineSpacing = 12.dp
internal val InlineGutter = 24.dp

internal val Shape7 = RoundedCornerShape(7.dp)
internal val Shape8 = RoundedCornerShape(8.dp)
internal val Shape10 = RoundedCornerShape(10.dp)
internal val Shape11 = RoundedCornerShape(11.dp)
internal val Shape12 = RoundedCornerShape(12.dp)
internal val Shape14 = RoundedCornerShape(14.dp)
internal val Shape20 = RoundedCornerShape(20.dp)
internal val Shape22 = RoundedCornerShape(22.dp)
internal val Pill50Shape = RoundedCornerShape(percent = 50)
internal val CapsulePillShape = SquirclePillShape()
internal val NowPlayingBottomScrim = dev.sonata.android.ui.smoothScrimBrush(
    from = Color.Black.copy(alpha = 0f),
    to = Color.Black.copy(alpha = 0.46f),
    startFraction = 0.38f,
)

internal data class NavTabSpec(
    val tab: AndroidTab,
    val label: String,
    val icon: ImageVector,
)

internal val PrimaryTabs = listOf(
    NavTabSpec(AndroidTab.Home, "Home", SonataIcons.Home),
    NavTabSpec(AndroidTab.Explore, "Explore", SonataIcons.TabExplore),
    NavTabSpec(AndroidTab.Radio, "Mix", SonataRadioWavesIcon),
    NavTabSpec(AndroidTab.Library, "Library", SonataIcons.TabLibrary),
    NavTabSpec(AndroidTab.Search, "Search", SonataIcons.TabSearch),
)


@Composable
internal fun Modifier.adaptiveLiquidGlass(
    shape: CornerBasedShape,
    fallbackColor: Color = LocalLunariaColors.current.eclipseSurface.copy(alpha = 0.92f),
    surfaceTint: Color? = null,
    chromaticAberration: Boolean = false,
): Modifier = sonataThemeGlassButton(
    shape = shape,
    surfaceTint = surfaceTint,
    fallbackColor = fallbackColor,
    chromaticAberration = chromaticAberration,
)


@Composable
internal fun FloatingTopChrome(
    navigationState: AppNavigationUiState,
    collectionBrowseId: String?,
    collectionTitle: String?,
    moodCategoryTitle: String?,
    query: String,
    signedIn: Boolean,
    accountProfile: AndroidAccountProfile?,
    showAllMoods: Boolean,
    showListeningHistory: Boolean = false,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
    onShareCollectionClick: (() -> Unit)? = null,
    onHistoryClick: () -> Unit,
    onAvatarClick: () -> Unit,
    modifier: Modifier = Modifier,
    scrollCollapseProvider: () -> Float = { 0f },
    detailSearchActive: Boolean = false,
    detailSearchQuery: String = "",
    detailSortOrder: DetailTrackSortOrder = DetailTrackSortOrder.DEFAULT,
    onToggleDetailSearch: () -> Unit = {},
    onDetailSearchQueryChange: (String) -> Unit = {},
    onDetailSortOrderChange: (DetailTrackSortOrder) -> Unit = {},
    onDetailMoreClick: (() -> Unit)? = null,
) {
    when (LocalLunariaColors.current.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> {
            CrimsonTopChrome(
                navigationState = navigationState,
                collectionBrowseId = collectionBrowseId,
                collectionTitle = collectionTitle,
                moodCategoryTitle = moodCategoryTitle,
                query = query,
                signedIn = signedIn,
                accountProfile = accountProfile,
                showAllMoods = showAllMoods,
                showListeningHistory = showListeningHistory,
                onBack = onBack,
                onQueryChange = onQueryChange,
                onSearchSubmit = onSearchSubmit,
                onShareCollectionClick = onShareCollectionClick,
                onHistoryClick = onHistoryClick,
                onAvatarClick = onAvatarClick,
                scrollCollapseProvider = scrollCollapseProvider,
                modifier = modifier,
            )
            return
        }
        DesignTheme.MATERIAL_3 -> {
            Material3TopChrome(
                navigationState = navigationState,
                collectionBrowseId = collectionBrowseId,
                collectionTitle = collectionTitle,
                moodCategoryTitle = moodCategoryTitle,
                query = query,
                signedIn = signedIn,
                accountProfile = accountProfile,
                showAllMoods = showAllMoods,
                showListeningHistory = showListeningHistory,
                onBack = onBack,
                onQueryChange = onQueryChange,
                onSearchSubmit = onSearchSubmit,
                onShareCollectionClick = onShareCollectionClick,
                onHistoryClick = onHistoryClick,
                onAvatarClick = onAvatarClick,
                scrollCollapseProvider = scrollCollapseProvider,
                modifier = modifier,
            )
            return
        }
        DesignTheme.BASIC -> Unit
    }
    val pillShape = remember { CircleShape }
    val showBack = collectionTitle != null || moodCategoryTitle != null || showAllMoods || showListeningHistory
    val showSearch = navigationState.activeTab == AndroidTab.Search && !showBack
    val glassInk = glassContentColor()
    val backIconTint = glassInk
    val context = LocalContext.current
    val themeTokens = LocalLunariaColors.current
    val safeTop = rememberSafeTopInset() + 8.dp

    if (!showBack && !showSearch) {
        SonataFloatingTopBar(
            signedIn = signedIn,
            accountProfile = accountProfile,
            scrollCollapseProvider = scrollCollapseProvider,
            onHistoryClick = onHistoryClick,
            onAvatarClick = onAvatarClick,
            modifier = modifier,
        )
        return
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = safeTop)
            .height(TopBarContentHeight)
            .padding(horizontal = PAGE_GUTTER),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showBack) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .adaptiveLiquidGlass(shape = pillShape, chromaticAberration = false)
                    .clip(pillShape)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                Icon(
                    imageVector = SonataIcons.ChevronLeft,
                    contentDescription = strings.back,
                    tint = backIconTint,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        if (showSearch) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                SearchField(
                    query = query,
                    onQueryChange = onQueryChange,
                    onSubmit = onSearchSubmit,
                    placeholder = dev.sonata.android.ui.i18n.LocalSonataStrings.current.searchPlaceholder,
                )
            }
        } else if (collectionTitle != null && detailSearchActive) {
            val strings = LocalSonataStrings.current
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                SearchField(
                    query = detailSearchQuery,
                    onQueryChange = onDetailSearchQueryChange,
                    onSubmit = {},
                    placeholder = strings.overhaulExtra.searchInPlaylist,
                )
            }
        } else {
            val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
            if (collectionTitle == null && moodCategoryTitle != null) {
                Text(
                    text = dev.sonata.android.ui.i18n.localizeMoodTitle(moodCategoryTitle, strings),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else if (showAllMoods) {
                Text(
                    text = strings.allMoodsAndGenres,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else if (showListeningHistory) {
                Text(
                    text = strings.listeningHistory,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
        }

        if (collectionTitle != null && showBack) {
            val capsuleShape = remember { SquirclePillShape() }
            val strings = LocalSonataStrings.current
            val shareChooserTitle = strings.share
            val detailShareClick = {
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
            var sortMenuExpanded by remember { mutableStateOf(false) }
            Box {
                Row(
                    modifier = Modifier
                        .height(48.dp)
                        .adaptiveLiquidGlass(shape = capsuleShape, chromaticAberration = false)
                        .clip(capsuleShape)
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(
                                if (detailSearchActive) glassInk.copy(alpha = 0.16f) else Color.Transparent,
                            )
                            .clickable(onClick = onToggleDetailSearch),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.TabSearch,
                            contentDescription = strings.overhaulExtra.searchInPlaylist,
                            tint = glassInk,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(18.dp)
                            .background(glassInk.copy(alpha = 0.18f)),
                    )
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(
                                if (detailSortOrder != DetailTrackSortOrder.DEFAULT) glassInk.copy(alpha = 0.16f) else Color.Transparent,
                            )
                            .clickable { sortMenuExpanded = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = DetailSortIcon,
                            contentDescription = strings.overhaulExtra.sortMenuTitle,
                            tint = glassInk,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(18.dp)
                            .background(glassInk.copy(alpha = 0.18f)),
                    )
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable {
                                if (onDetailMoreClick != null) {
                                    onDetailMoreClick()
                                } else {
                                    detailShareClick()
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.MoreHoriz,
                            contentDescription = strings.options,
                            tint = glassInk,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }

                val menuShape = RoundedCornerShape(18.dp)
                DropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { sortMenuExpanded = false },
                    shape = menuShape,
                    containerColor = themeTokens.eclipseSurface.copy(alpha = 0.94f),
                    border = androidx.compose.foundation.BorderStroke(0.75.dp, themeTokens.cardStroke),
                ) {
                    val sortOptions = listOf(
                        DetailTrackSortOrder.DATE_ADDED to strings.overhaulExtra.sortDateAdded,
                        DetailTrackSortOrder.DEFAULT to strings.overhaulExtra.sortDefaultOrder,
                        DetailTrackSortOrder.TITLE_ASC to strings.overhaulExtra.sortTitleAsc,
                        DetailTrackSortOrder.TITLE_DESC to strings.overhaulExtra.sortTitleDesc,
                    )
                    sortOptions.forEach { (order, label) ->
                        val selected = detailSortOrder == order
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    color = themeTokens.onSurfacePrimary,
                                )
                            },
                            trailingIcon = if (selected) {
                                {
                                    Icon(
                                        imageVector = SonataIcons.Check,
                                        contentDescription = null,
                                        tint = themeTokens.onSurfacePrimary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                onDetailSortOrderChange(order)
                                sortMenuExpanded = false
                            },
                        )
                    }
                }
            }
        } else if (!showSearch) {
            val capsuleShape = remember { SquirclePillShape() }
            Row(
                modifier = Modifier
                    .height(48.dp)
                    .adaptiveLiquidGlass(shape = capsuleShape, chromaticAberration = false)
                    .clip(capsuleShape)
                    .padding(horizontal = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!showListeningHistory) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onHistoryClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.History,
                            contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.listeningHistory,
                            tint = glassInk,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(18.dp)
                            .background(glassInk.copy(alpha = 0.18f)),
                    )
                }
                AvatarCircleContent(
                    profile = accountProfile,
                    signedIn = signedIn,
                    size = 34.dp,
                    onClick = onAvatarClick,
                )
            }
        }
    }
}

@Composable
internal fun SonataFloatingTopBar(
    signedIn: Boolean,
    accountProfile: AndroidAccountProfile?,
    scrollCollapseProvider: () -> Float,
    onHistoryClick: () -> Unit,
    onAvatarClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalSonataStrings.current
    val glassInk = glassContentColor()
    val safeTop = rememberSafeTopInset() + 8.dp
    val density = LocalDensity.current
    val collapseShiftPx = with(density) { 42.dp.toPx() }
    val capsuleShape = remember { SquirclePillShape() }
    val isInteractive by remember(scrollCollapseProvider) {
        androidx.compose.runtime.derivedStateOf { scrollCollapseProvider() < 0.65f }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = safeTop)
            .height(TopBarContentHeight)
            .padding(horizontal = PAGE_GUTTER)
            .graphicsLayer {
                val p = scrollCollapseProvider().coerceIn(0f, 1f)
                alpha = (1f - p * 1.15f).coerceIn(0f, 1f)
                translationY = -collapseShiftPx * p
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .adaptiveLiquidGlass(shape = CircleShape, chromaticAberration = false)
                .clip(CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            SonataThemeHeaderLogo(size = 30.dp)
        }

        Row(
            modifier = Modifier
                .height(48.dp)
                .adaptiveLiquidGlass(shape = capsuleShape, chromaticAberration = false)
                .clip(capsuleShape)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .clickable(enabled = isInteractive, onClick = onHistoryClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.History,
                    contentDescription = strings.listeningHistory,
                    tint = glassInk,
                    modifier = Modifier.size(19.dp),
                )
            }
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(18.dp)
                    .background(glassInk.copy(alpha = 0.18f)),
            )
            AvatarCircleContent(
                profile = accountProfile,
                signedIn = signedIn,
                size = 34.dp,
                enabled = isInteractive,
                onClick = onAvatarClick,
            )
        }
    }
}

private val DetailSortIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "DetailSort",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
        ) {
            moveTo(4f, 7f); lineTo(20f, 7f)
            moveTo(6.5f, 12f); lineTo(17.5f, 12f)
            moveTo(9.5f, 17f); lineTo(14.5f, 17f)
        }
    }.build()
}

@Composable
internal fun AvatarCircleContent(
    profile: AndroidAccountProfile?,
    signedIn: Boolean,
    size: Dp,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val avatar = if (signedIn) profile?.avatarUrl else null
    val avatarRequest = rememberArtworkRequest(avatar, 128, 128)
    val glassInk = glassContentColor()
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(glassInk.copy(alpha = 0.08f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (avatarRequest != null) {
            AsyncImage(
                model = avatarRequest,
                contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.account,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(CircleShape),
            )
        } else {
            Icon(
                imageVector = SonataIcons.Person,
                contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.account,
                tint = glassInk,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

internal val DetailShareIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "DetailShare",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(8.6f, 13.5f); lineTo(15.4f, 17.5f)
            moveTo(15.4f, 6.5f); lineTo(8.6f, 10.5f)
        }
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            fill = SolidColor(Color.Black),
        ) {
            for ((cx, cy) in listOf(18f to 5f, 6f to 12f, 18f to 19f)) {
                moveTo(cx + 2.4f, cy)
                arcToRelative(2.4f, 2.4f, 0f, true, true, -4.8f, 0f)
                arcToRelative(2.4f, 2.4f, 0f, true, true, 4.8f, 0f)
                close()
            }
        }
    }.build()
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun SonataGlassNavBar(
    selectedTab: AndroidTab,
    onTabSelected: (AndroidTab) -> Unit,
    scrollConnection: FloatingTabBarScrollConnection,
    activeTrack: AndroidTrack?,
    isPlaying: Boolean,
    isBuffering: Boolean,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onExpand: () -> Unit,
    personalOnlyMode: Boolean = false,
) {
    val themeTokens = LocalLunariaColors.current
    when (themeTokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> {
            CrimsonBottomChrome(
                selectedTab = selectedTab,
                onTabSelected = onTabSelected,
                activeTrack = activeTrack,
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                onPlayPause = onPlayPause,
                onNext = onNext,
                onPrevious = onPrevious,
                onExpand = onExpand,
                personalOnlyMode = personalOnlyMode,
            )
            return
        }
        DesignTheme.MATERIAL_3 -> {
            Material3BottomChrome(
                selectedTab = selectedTab,
                onTabSelected = onTabSelected,
                activeTrack = activeTrack,
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                onPlayPause = onPlayPause,
                onNext = onNext,
                onPrevious = onPrevious,
                onExpand = onExpand,
                personalOnlyMode = personalOnlyMode,
            )
            return
        }
        DesignTheme.BASIC -> Unit
    }
    val glassSupported = LocalLiquidGlassEnabled.current && isGlassSupported()
    val reduceBlur = LocalReduceDynamicBlur.current
    val contentColor = glassContentColor()
    val selectedColor = dev.sonata.android.ui.sonataThemeAccent()
    val unselectedColor = contentColor.copy(alpha = 0.58f)
    val fallbackSurface = themeTokens.eclipseSurface
    val strings = LocalSonataStrings.current
    val visibleTabs = remember(personalOnlyMode) {
        if (personalOnlyMode) {
            PrimaryTabs.filter {
                it.tab == AndroidTab.Home ||
                    it.tab == AndroidTab.Radio ||
                    it.tab == AndroidTab.Library ||
                    it.tab == AndroidTab.Search
            }
        } else {
            PrimaryTabs
        }
    }
    val selectedIndex = visibleTabs.indexOfFirst { it.tab == selectedTab }.coerceAtLeast(0)
    val tabClickCallbacks = remember(visibleTabs, onTabSelected) {
        visibleTabs.map { spec -> { onTabSelected(spec.tab) } }
    }
    val navBarShape = themeTokens.navBarShape
    val miniPlayerShape = themeTokens.miniPlayerShape
    val glassSurface: @Composable () -> Modifier = remember(
        navBarShape,
        fallbackSurface,
        themeTokens.designTheme,
        themeTokens.isDark,
        glassSupported,
        reduceBlur,
    ) {
        {
            Modifier.adaptiveLiquidGlass(
                shape = navBarShape,
                fallbackColor = fallbackSurface,
            )
        }
    }
    val miniGlassSurface: @Composable () -> Modifier = remember(
        miniPlayerShape,
        fallbackSurface,
        themeTokens.designTheme,
        themeTokens.isDark,
        glassSupported,
        reduceBlur,
    ) {
        {
            Modifier.adaptiveLiquidGlass(
                shape = miniPlayerShape,
                fallbackColor = fallbackSurface,
            )
        }
    }

    FloatingTabBar(
        selectedTabKey = selectedIndex,
        scrollConnection = scrollConnection,
        modifier = Modifier
            .navigationBarsPadding()
            .padding(horizontal = BAR_GUTTER)
            .padding(bottom = NavBarLift)
            .fillMaxWidth(),
        mergeStandaloneWhenExpanded = true,
        tabBarContentModifier = glassSurface,
        inlineAccessory = activeTrack?.let { track ->
            { accessoryModifier, _ ->
                GlassMiniPlayer(
                    track = track,
                    isInline = true,
                    isPlaying = isPlaying,
                    isBuffering = isBuffering,
                    contentColor = contentColor,
                    onPlayPause = onPlayPause,
                    onNext = onNext,
                    onPrevious = onPrevious,
                    onExpand = onExpand,
                    modifier = accessoryModifier.then(miniGlassSurface()),
                )
            }
        },
        expandedAccessory = activeTrack?.let { track ->
            { accessoryModifier, _ ->
                GlassMiniPlayer(
                    track = track,
                    isInline = false,
                    isPlaying = isPlaying,
                    isBuffering = isBuffering,
                    contentColor = contentColor,
                    onPlayPause = onPlayPause,
                    onNext = onNext,
                    onPrevious = onPrevious,
                    onExpand = onExpand,
                    modifier = accessoryModifier.fillMaxWidth().then(miniGlassSurface()),
                )
            }
        },
        colors = FloatingTabBarDefaults.colors(
            backgroundColor = if (glassSupported) Color.Transparent else fallbackSurface,
            accessoryBackgroundColor = if (glassSupported) Color.Transparent else fallbackSurface,
            indicatorColor = Color.Transparent,
        ),
        shapes = FloatingTabBarDefaults.shapes(
            tabBarShape = navBarShape,
            accessoryShape = miniPlayerShape,
        ),
        elevations = FloatingTabBarDefaults.elevations(
            inlineElevation = 0.dp,
            expandedElevation = 0.dp,
        ),
        sizes = FloatingTabBarDefaults.sizes(
            tabBarContentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
            tabExpandedContentPadding = PaddingValues(vertical = 6.dp),
            inlineComponentSpacing = InlineSpacing,
            inlineBarPadding = PaddingValues(
                start = InlineGutter - BAR_GUTTER,
                end = InlineGutter - BAR_GUTTER,
                bottom = 4.dp,
            ),
        ),
        contentKey = remember(selectedIndex, contentColor, strings, personalOnlyMode) {
            listOf(selectedIndex, contentColor, strings, personalOnlyMode)
        },
    ) {
        visibleTabs.forEachIndexed { index, spec ->
            val tabLabel = when (spec.tab) {
                AndroidTab.Home -> strings.tabHome
                AndroidTab.Explore -> strings.tabExplore
                AndroidTab.Radio -> strings.tabRadio
                AndroidTab.Library -> strings.tabLibrary
                AndroidTab.Search -> strings.tabSearch
            }
            val isSelected = index == selectedIndex
            val tint = if (isSelected) selectedColor else unselectedColor
            val onClick = tabClickCallbacks[index]
            if (index == visibleTabs.lastIndex) {
                standaloneTab(
                    key = index,
                    icon = {
                        Icon(
                            imageVector = spec.icon,
                            contentDescription = tabLabel,
                            tint = tint,
                            modifier = Modifier
                                .size(SonataTabIconSize)
                                .graphicsLayer {
                                    val s = if (isSelected) 1.08f else 1f
                                    scaleX = s
                                    scaleY = s
                                },
                        )
                    },
                    onClick = onClick,
                    title = {
                        NavTabLabel(
                            text = tabLabel,
                            isSelected = isSelected,
                            color = tint,
                        )
                    },
                )
            } else {
                tab(
                    key = index,
                    icon = {
                        Icon(
                            imageVector = spec.icon,
                            contentDescription = tabLabel,
                            tint = tint,
                            modifier = Modifier
                                .size(SonataTabIconSize)
                                .graphicsLayer {
                                    val s = if (isSelected) 1.08f else 1f
                                    scaleX = s
                                    scaleY = s
                                },
                        )
                    },
                    title = {
                        NavTabLabel(
                            text = tabLabel,
                            isSelected = isSelected,
                            color = tint,
                        )
                    },
                    onClick = onClick,
                )
            }
        }
    }
}

@Composable
private fun NavTabLabel(
    text: String,
    isSelected: Boolean,
    color: Color,
) {
    val baseDensity = LocalDensity.current
    val cappedDensity = remember(baseDensity) {
        Density(
            density = baseDensity.density,
            fontScale = baseDensity.fontScale.coerceAtMost(1.1f),
        )
    }
    var fontSizeSp by remember(text) { mutableStateOf(10f) }
    CompositionLocalProvider(LocalDensity provides cappedDensity) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = fontSizeSp.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            ),
            color = color,
            softWrap = false,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            onTextLayout = { result ->
                if ((result.hasVisualOverflow || result.didOverflowWidth) && fontSizeSp > 7.5f) {
                    fontSizeSp = (fontSizeSp - 0.5f).coerceAtLeast(7.5f)
                }
            },
            modifier = Modifier
                .padding(top = 2.dp, start = 1.dp, end = 1.dp),
        )
    }
}

@Composable
internal fun GlassMiniPlayer(
    track: AndroidTrack,
    isInline: Boolean,
    isPlaying: Boolean,
    isBuffering: Boolean,
    contentColor: Color,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val themeTokens = LocalLunariaColors.current
    val pressSource = remember { MutableInteractionSource() }
    val isPressed by pressSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 1.03f else 1f,
        animationSpec = spring(stiffness = 400f),
        label = "miniPressScale",
    )
    val barHeight = when {
        isInline -> 48.dp
        else -> themeTokens.miniPlayerHeight
    }
    val artSize = when {
        isInline -> 34.dp
        else -> 40.dp
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(barHeight)
            .pointerInput(onNext, onPrevious) {
                var totalX = 0f
                detectHorizontalDragGestures(
                    onDragStart = { totalX = 0f },
                    onHorizontalDrag = { change, amount ->
                        change.consume()
                        totalX += amount
                    },
                    onDragEnd = {
                        if (totalX < -72f) onNext()
                        else if (totalX > 72f) onPrevious()
                    },
                )
            }
            .pointerInput(onExpand) {
                var totalY = 0f
                detectVerticalDragGestures(
                    onDragStart = { totalY = 0f },
                    onVerticalDrag = { change, amount ->
                        change.consume()
                        totalY += amount
                    },
                    onDragEnd = {
                        if (totalY < -54f) onExpand()
                    },
                )
            }
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .then(modifier)
            .clickable(
                interactionSource = pressSource,
                indication = null,
                onClick = onExpand,
            ),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 12.dp,
                    end = if (isInline) 6.dp else 10.dp,
                    top = 5.dp,
                    bottom = 5.dp,
                ),
        ) {
            val artShape = RoundedCornerShape(12.dp)
            Box(
                modifier = Modifier
                    .size(artSize)
                    .clip(artShape)
                    .background(themeTokens.onSurfacePrimary.copy(alpha = 0.08f))
                    .border(0.5.dp, themeTokens.cardStroke.copy(alpha = 0.65f), artShape),
                contentAlignment = Alignment.Center,
            ) {
                val thumb = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
                val thumbRequest = rememberArtworkRequest(thumb, ROW_ART_PX, ROW_ART_PX)
                if (thumbRequest != null) {
                    AsyncImage(
                        model = thumbRequest,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = SonataIcons.MusicNote,
                        contentDescription = null,
                        tint = contentColor.copy(alpha = 0.7f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Spacer(Modifier.width(if (isInline) 8.dp else 12.dp))
            if (themeTokens.isBasic || isInline) {
                // Violet stacked two-line layout (`Violet.png`): Bold title above soft orchid artist.
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clipToBounds(),
                ) {
                    MarqueeText(
                        text = track.title,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = if (isInline) 13.5.sp else 15.5.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = contentColor,
                        enabled = isPlaying,
                    )
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = if (isInline) 11.5.sp else 13.sp),
                        color = themeTokens.onSurfaceSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                // Moonflower inline capsule layout (`moonflower.png`): "Saturn Return — Luma Vale".
                val inlineLine = remember(track.title, track.artist, contentColor, themeTokens.onSurfaceSecondary) {
                    buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = contentColor)) {
                            append(track.title)
                        }
                        if (track.artist.isNotBlank()) {
                            withStyle(SpanStyle(fontWeight = FontWeight.Normal, color = themeTokens.onSurfaceSecondary)) {
                                append(" — ")
                                append(track.artist)
                            }
                        }
                    }
                }
                Text(
                    text = inlineLine,
                    style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.5.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            if (isBuffering) {
                Box(
                    modifier = Modifier.size(if (isInline) 34.dp else 40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        color = contentColor,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                val miniStrings = LocalSonataStrings.current
                val playAccent = dev.sonata.android.ui.sonataThemeAccent()
                IconButton(
                    onClick = onPlayPause,
                    modifier = Modifier
                        .size(if (isInline) 34.dp else 40.dp)
                        .then(
                            if (isPlaying && !isInline) {
                                Modifier
                                    .clip(CircleShape)
                                    .background(playAccent.copy(alpha = 0.16f), CircleShape)
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    Icon(
                        imageVector = if (isPlaying) SonataIcons.Pause else SonataIcons.Play,
                        contentDescription = if (isPlaying) miniStrings.pause else miniStrings.play,
                        tint = if (isPlaying) playAccent else contentColor,
                        modifier = Modifier.size(if (isInline) 18.dp else 20.dp),
                    )
                }
            }
            if (!isInline) {
                val nextDesc = LocalSonataStrings.current.next
                IconButton(
                    onClick = onNext,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        imageVector = SonataIcons.FastForward,
                        contentDescription = nextDesc,
                        tint = contentColor,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
    }
}
