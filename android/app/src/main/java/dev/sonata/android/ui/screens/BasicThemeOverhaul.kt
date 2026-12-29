/*
 * Monochrome Editorial Theme-Specific UI Overhaul ("Basic" Theme) for Sonata Android.
 *
 * All layouts in this file are rendered ONLY when DesignTheme.BASIC is active,
 * preserving Violet and Moonflower screens completely untouched.
 *
 * - Home display title & Find Your Mood duotone sleeves
 * - Explore screen (big "Explore" heading + responsive 2/3/4-col duotone mood grid)
 * - Release / Album / Playlist detail header (centered framed sleeve or full-bleed cover + Shuffle / Play / Download bar)
 * - Artist profile header (full-bleed fading photo + 52dp / 70dp / 52dp action circles)
 */
package dev.sonata.android.ui.screens

import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import dev.sonata.android.ui.components.SonataEditorialCard
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.HOME_TRACK_ROWS
import dev.sonata.android.HomeChartCard
import dev.sonata.android.HomeChartTrack
import dev.sonata.android.HomeShelfLayout
import dev.sonata.android.classifyHomeShelfLayout
import dev.sonata.android.isMusicVideoShelfTitle
import dev.sonata.android.resolveMoodDrawableFallback
import dev.sonata.android.resolveShelfTrackItems
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.HEADER_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.components.SonataArtistCircleCard
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.i18n.homeChart
import dev.sonata.android.ui.i18n.localizeHomeSubtitle
import dev.sonata.android.ui.i18n.localizeShelfTitle
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.sonataThemeAccent
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.LocalLunariaColors
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidMoodCategory
import uniffi.sonata_android.AndroidTrack

// ---- Basic theme geometry constants -----------------------------------------

private val BasicMoodCardShape = RoundedCornerShape(12.dp)
private const val BasicMoodCardAspect = 1.72f
private const val BasicMoodStripeFraction = 0.09f
private val BasicMoodSpacing = 12.dp

private val BasicSleeveShape = RoundedCornerShape(16.dp)
private val BasicActionPillShape = RoundedCornerShape(12.dp)
private val BasicReleaseSideButton = 52.dp
private val BasicReleaseActionGap = 12.dp
private val BasicReleaseActionsMaxWidth = 360.dp

private val BasicArtistPlayButton = 70.dp
private val BasicArtistSideButton = 52.dp
private val BasicArtistActionGap = 24.dp

/**
 * Clean Sonata Signature masthead rendered at the top of the Home feed.
 */
@Composable
fun BasicHomeTitle(
    title: String = dev.sonata.android.ui.i18n.LocalSonataStrings.current.homeHeading,
    subtitle: String = "",
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(
            start = PAGE_GUTTER,
            end = PAGE_GUTTER,
            top = 8.dp,
            bottom = 12.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.displayLarge.copy(
                fontSize = 36.sp,
                lineHeight = 40.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-1.1).sp,
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Compact 2-column (3-column on tablets) bento quick-resume grid placed right below the Home
 * masthead for immediate one-tap listening above the fold.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SonataQuickResumeBentoGrid(
    tracks: List<AndroidTrack>,
    activeTrackId: String?,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val items = remember(tracks) { tracks.take(6) }
    if (items.isEmpty()) return
    val tokens = LocalLunariaColors.current
    val accent = sonataThemeAccent()
    val haptics = LocalHapticFeedback.current
    val columns = if (LocalConfiguration.current.screenWidthDp >= 600) 3 else 2
    val rows = remember(items, columns) { items.chunked(columns) }
    val tileShape = remember { RoundedCornerShape(14.dp) }
    val artShape = remember { RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PAGE_GUTTER),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowItems.forEach { track ->
                    val isCurrent = activeTrackId != null && track.id == activeTrackId
                    val bounds = rememberLayoutBoundsHolder()
                    val thumb = remember(track.id, track.thumbnailUrl) {
                        track.effectiveArtworkAt(ROW_ART_PX)
                    }
                    val req = rememberArtworkRequest(thumb, 180, 180)

                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(58.dp)
                            .onGloballyPositioned { bounds.coordinates = it }
                            .then(
                                if (isCurrent) {
                                    Modifier.shadow(
                                        elevation = 8.dp,
                                        shape = tileShape,
                                        spotColor = tokens.activeGlowColor,
                                        ambientColor = tokens.activeGlowColor,
                                    )
                                } else {
                                    Modifier
                                },
                            )
                            .clip(tileShape)
                            .background(
                                if (isCurrent) {
                                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.86f)
                                },
                            )
                            .border(
                                width = if (isCurrent) 1.dp else 0.5.dp,
                                brush = if (isCurrent) {
                                    Brush.linearGradient(
                                        0f to tokens.petalLavender,
                                        1f to tokens.petalLavender.copy(alpha = 0.45f),
                                    )
                                } else {
                                    Brush.linearGradient(
                                        0f to tokens.glassRimTopLeft.copy(alpha = if (tokens.isDark) 0.16f else 0.35f),
                                        1f to tokens.cardStroke.copy(alpha = 0.45f),
                                    )
                                },
                                shape = tileShape,
                            )
                            .combinedClickable(
                                onClick = { onPlayTrack(track, tracks) },
                                onLongClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onTrackLongClick(track, bounds.boundsInRoot())
                                },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(58.dp)
                                .clip(artShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (req != null) {
                                AsyncImage(
                                    model = req,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Icon(
                                    imageVector = SonataIcons.MusicNote,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        Text(
                            text = track.title,
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontSize = 13.sp,
                                lineHeight = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = if (isCurrent) accent else MaterialTheme.colorScheme.onBackground,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 10.dp, end = if (isCurrent) 6.dp else 10.dp),
                        )
                        if (isCurrent) {
                            Icon(
                                imageVector = SonataIcons.GraphicEq,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier
                                    .padding(end = 10.dp)
                                    .size(16.dp),
                            )
                        }
                    }
                }
                repeat(columns - rowItems.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

/**
 * Duotone mood/genre sleeve card:
 * A solid vertical accent stripe on the left + a duotone `ColorMatrix`-mapped
 * cover sleeve on the right + soft top shade + bold white title anchored top-start.
 */
@Composable
fun BasicMoodSleeveCard(
    title: String,
    artworkUrl: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @DrawableRes artworkDrawableRes: Int? = null,
    accentColor: Color? = null,
    titleStyle: TextStyle = MaterialTheme.typography.titleMedium,
) {
    val tone = remember(title, accentColor) { buildBasicMoodTone(title, accentColor) }
    val sizedUrl = remember(artworkUrl) { artworkUrl?.artworkAt(CARD_ART_PX) }
    val req = rememberArtworkRequest(sizedUrl, 360, 220)

    Box(
        modifier = modifier
            .clip(BasicMoodCardShape)
            .background(tone.stripe)
            .border(0.5.dp, Color.White.copy(alpha = 0.18f), BasicMoodCardShape)
            .clickable(onClick = onClick),
    ) {
        if (artworkDrawableRes != null) {
            Image(
                painter = painterResource(artworkDrawableRes),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                Modifier
                    .matchParentSize()
                    .background(
                        dev.sonata.android.ui.smoothScrimBrush(
                            from = Color.Black.copy(alpha = 0.34f),
                            to = Color.Black.copy(alpha = 0.06f),
                            endFraction = 0.72f,
                        ),
                    ),
            )
        } else {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .fillMaxWidth(1f - BasicMoodStripeFraction)
                    .background(tone.placeholder),
            ) {
                if (req != null) {
                    AsyncImage(
                        model = req,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        colorFilter = tone.duotone,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Box(
                Modifier
                    .matchParentSize()
                    .background(
                        dev.sonata.android.ui.smoothScrimBrush(
                            from = Color.Black.copy(alpha = 0.24f),
                            to = Color.Black.copy(alpha = 0f),
                            endFraction = 0.62f,
                        ),
                    ),
            )
        }
        Text(
            text = title,
            style = titleStyle.copy(
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.35f),
                    offset = Offset(0f, 1f),
                    blurRadius = 6f,
                ),
            ),
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}

/**
 * Monochrome Basic Explore screen (large "Explore" heading + responsive 2/3/4-column
 * grid of duotone mood sleeve cards).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BasicExploreScreen(
    moodCards: List<AndroidHomeCard>,
    @Suppress("UNUSED_PARAMETER") artPool: List<String>,
    listState: LazyListState,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onOpenMood: (String) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    moodCategories: List<AndroidMoodCategory> = emptyList(),
    onOpenMoodCategory: (String, String, String) -> Unit = { title, _, _ -> onOpenMood(title) },
    personalizedHeroCards: List<AndroidHomeCard> = emptyList(),
    viralHitsTracks: List<AndroidTrack> = emptyList(),
    exploreShelves: List<AndroidHomeShelf> = emptyList(),
    onOpenCard: (AndroidHomeCard) -> Unit = {},
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit = { _, _ -> },
    onStartDiscoveryStation: () -> Unit = {},
) {
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        modifier = modifier.fillMaxSize(),
    ) {
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                contentPadding = contentPadding,
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "basic_explore_title", contentType = "basic_title") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = PAGE_GUTTER,
                                end = PAGE_GUTTER,
                                top = 8.dp,
                                bottom = 14.dp,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.exploreHeading,
                            style = MaterialTheme.typography.displayLarge.copy(
                                fontSize = 34.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = (-0.5).sp,
                            ),
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        val discoverLabel = dev.sonata.android.ui.i18n.LocalSonataStrings.current.discoveryStation
                        val tokens = LocalLunariaColors.current
                        val haptics = LocalHapticFeedback.current
                        val pillFill = if (tokens.isDark) BasicPalette.DarkSurfaceVariant else BasicPalette.LightSurfaceVariant
                        Row(
                            modifier = Modifier
                                .heightIn(min = 38.dp)
                                .clip(RoundedCornerShape(50))
                                .background(pillFill)
                                .border(0.75.dp, tokens.cardStroke, RoundedCornerShape(50))
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onStartDiscoveryStation()
                                }
                                .padding(horizontal = 13.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = SonataIcons.Sparkles,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = discoverLabel,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (personalizedHeroCards.isNotEmpty()) {
                    item(key = "basic_explore_picks", contentType = "basic_explore_picks") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(bottom = 18.dp),
                        ) {
                            itemsIndexed(
                                items = personalizedHeroCards,
                                key = { idx, c -> "basic_pick_${idx}_${c.kind}_${c.id}" },
                            ) { _, card ->
                                val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                                SonataEditorialCard(
                                    title = card.title,
                                    subtitle = localizeHomeSubtitle(card.subtitle, card.kind, strings),
                                    artworkUrl = card.thumbnailUrl,
                                    onClick = { onOpenCard(card) },
                                    width = 148.dp,
                                )
                            }
                        }
                    }
                }
                if (viralHitsTracks.isNotEmpty()) {
                    item(key = "basic_explore_charts", contentType = "basic_explore_charts") {
                        Column(Modifier.padding(bottom = 18.dp)) {
                            Text(
                                text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.trendingViralHits,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                            )
                            val cols = remember(viralHitsTracks) { viralHitsTracks.chunked(4) }
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(
                                    items = cols,
                                    key = { idx, col -> "basic_viral_${idx}_${col.first().id}" },
                                ) { _, col ->
                                    Column(
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.width(272.dp),
                                    ) {
                                        col.forEach { track ->
                                            val artUrl = remember(track.id, track.thumbnailUrl) {
                                                track.effectiveArtworkAt(CARD_ART_PX)
                                            }
                                            val artReq = rememberArtworkRequest(artUrl, 192, 192)
                                            val thumbPlaceholder = if (LocalLunariaColors.current.isDark) {
                                                BasicPalette.DarkSurfaceVariant
                                            } else {
                                                BasicPalette.LightSurfaceVariant
                                            }
                                            val rowTokens = LocalLunariaColors.current
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = 54.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .clickable { onPlayTrack(track, viralHitsTracks) }
                                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(46.dp)
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .background(thumbPlaceholder)
                                                        .border(0.5.dp, rowTokens.cardStroke, RoundedCornerShape(8.dp)),
                                                ) {
                                                    if (artReq != null) {
                                                        AsyncImage(
                                                            model = artReq,
                                                            contentDescription = track.title,
                                                            contentScale = ContentScale.Crop,
                                                            modifier = Modifier.fillMaxSize(),
                                                        )
                                                    }
                                                }
                                                Column(Modifier.weight(1f)) {
                                                    Text(
                                                        text = track.title,
                                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                                        color = MaterialTheme.colorScheme.onBackground,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        text = track.artist,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                itemsIndexed(
                    items = exploreShelves,
                    key = { shelfIdx, shelf -> "basic_explore_shelf_${shelfIdx}_${shelf.title}" },
                    contentType = { _, _ -> "basic_explore_shelf" },
                ) { shelfIdx, shelf ->
                    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                    val shelfCards = remember(shelf.cards) {
                        shelf.cards.filter { it.kind != AndroidHomeCardKind.MOOD }
                    }
                    val layout = remember(shelf, shelfCards) {
                        classifyHomeShelfLayout(shelf, shelfCards)
                    }
                    val listTracks = remember(shelf) { resolveShelfTrackItems(shelf) }
                    val ranked = homeChart(shelf.title) != null
                    if (layout == HomeShelfLayout.LIST && listTracks.isNotEmpty()) {
                        val cols = remember(listTracks) { listTracks.chunked(HOME_TRACK_ROWS) }
                        Column(Modifier.padding(bottom = 20.dp)) {
                            dev.sonata.android.SectionHeader(
                                title = localizeShelfTitle(shelf.title, strings),
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(
                                    items = cols,
                                    key = { page, col -> "basic_shelf_tracks_${shelfIdx}_${page}_${col.first().id}" },
                                ) { page, col ->
                                    Column(
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.width(284.dp),
                                    ) {
                                        col.forEachIndexed { rowIdx, track ->
                                            val artUrl = remember(track.id, track.thumbnailUrl) {
                                                track.effectiveArtworkAt(CARD_ART_PX)
                                            }
                                            val artReq = rememberArtworkRequest(artUrl, 192, 192)
                                            val thumbPlaceholder = if (LocalLunariaColors.current.isDark) {
                                                BasicPalette.DarkSurfaceVariant
                                            } else {
                                                BasicPalette.LightSurfaceVariant
                                            }
                                            HomeChartTrack(ranked, page, rowIdx) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .heightIn(min = 52.dp)
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .clickable { onPlayTrack(track, listTracks) }
                                                        .padding(horizontal = 4.dp, vertical = 4.dp),
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(46.dp)
                                                            .clip(RoundedCornerShape(8.dp))
                                                            .then(
                                                                if (artReq == null) {
                                                                    Modifier.background(thumbPlaceholder)
                                                                } else {
                                                                    Modifier
                                                                },
                                                            ),
                                                    ) {
                                                        if (artReq != null) {
                                                            AsyncImage(
                                                                model = artReq,
                                                                contentDescription = track.title,
                                                                contentScale = ContentScale.Crop,
                                                                modifier = Modifier.fillMaxSize(),
                                                            )
                                                        }
                                                    }
                                                    Column(Modifier.weight(1f)) {
                                                        Text(
                                                            text = track.title,
                                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                                            color = MaterialTheme.colorScheme.onBackground,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                        Text(
                                                            text = track.artist,
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (shelfCards.isNotEmpty()) {
                        val isVideoExploreShelf = remember(shelf.title) {
                            isMusicVideoShelfTitle(shelf.title)
                        }
                        Column(Modifier.padding(bottom = 20.dp)) {
                            dev.sonata.android.SectionHeader(
                                title = localizeShelfTitle(shelf.title, strings),
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(
                                    items = shelfCards,
                                    key = { idx, c -> "basic_shelf_${shelfIdx}_${shelf.title}_${idx}_${c.id}" },
                                ) { cardIdx, card ->
                                    val dispatchCard = if (isVideoExploreShelf && card.track != null && card.kind != AndroidHomeCardKind.VIDEO) {
                                        card.copy(kind = AndroidHomeCardKind.VIDEO)
                                    } else {
                                        card
                                    }
                                    HomeChartCard(ranked && !isVideoExploreShelf, cardIdx) {
                                        if (card.kind == AndroidHomeCardKind.ARTIST) {
                                            SonataArtistCircleCard(
                                                name = card.title,
                                                diameter = if (ranked) 144.dp else 124.dp,
                                                artworkUrl = card.thumbnailUrl,
                                                onClick = { onOpenCard(dispatchCard) },
                                            )
                                        } else {
                                            SonataEditorialCard(
                                                title = card.title,
                                                subtitle = localizeHomeSubtitle(card.subtitle, card.kind, strings),
                                                artworkUrl = card.thumbnailUrl,
                                                onClick = { onOpenCard(dispatchCard) },
                                                width = 148.dp,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Release / Album / Playlist Detail Header for Basic theme:
 * Centered framed square sleeve (or optional full-bleed dissolving cover when
 * [fullScreenDetailCover] is enabled), centered bold title + clickable artist + metadata,
 * and centered 50dp Shuffle / Play Pill / 50dp Download row.
 */
@Composable
fun BasicDetailHeroHeader(
    title: String,
    subtitle: String?,
    kindLabel: String?,
    year: String?,
    trackCount: Int,
    artworkUrl: String?,
    topInset: Dp,
    onPlayAll: () -> Unit,
    isShuffleEnabled: Boolean = false,
    onToggleShuffle: () -> Unit,
    onDownloadAll: (() -> Unit)?,
    isDownloading: Boolean,
    isSynced: Boolean = false,
    allDownloaded: Boolean,
    isSavedInLibrary: Boolean = false,
    onToggleSaveToLibrary: (() -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") onMoreOptions: (() -> Unit)? = null,
    onOpenArtist: (() -> Unit)?,
    fullScreenDetailCover: Boolean = true,
    collageCoverUrls: List<String> = emptyList(),
) {
    val tokens = LocalLunariaColors.current
    val config = LocalConfiguration.current
    val isLandscape = config.screenWidthDp > config.screenHeightDp
    val sleeveSize = if (isLandscape) {
        (config.screenHeightDp * 0.36f).coerceIn(170f, 230f).dp
    } else {
        (config.screenWidthDp * 0.64f).coerceIn(200f, 280f).dp
    }
    val heroArtUrl = remember(artworkUrl) { artworkUrl?.artworkAt(HEADER_ART_PX) }
    val heroReq = rememberArtworkRequest(heroArtUrl, 1080, 1080)

    val bgColor = if (tokens.isDark) BasicPalette.DarkBackground else BasicPalette.LightBackground
    val primaryFill = if (tokens.isDark) Color.White else Color.Black
    val primaryContent = if (tokens.isDark) Color.Black else Color.White
    val secondaryFill = if (tokens.isDark) BasicPalette.DarkSurfaceVariant else BasicPalette.LightSurfaceVariant
    val primaryText = if (tokens.isDark) Color.White else Color.Black
    val secondaryText = if (tokens.isDark) BasicPalette.DarkOnSurfaceVariant else BasicPalette.LightOnSurfaceVariant

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                top = if (fullScreenDetailCover) 0.dp else topInset + 12.dp,
                bottom = 18.dp,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (fullScreenDetailCover) {
            val bleedHeight = if (isLandscape) {
                (config.screenHeightDp * 0.46f).coerceIn(220f, 320f).dp
            } else {
                (config.screenWidthDp * 0.86f).coerceIn(280f, 430f).dp
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(bleedHeight + topInset)
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithCache {
                        val fadeBrush = Brush.verticalGradient(
                            colorStops = dev.sonata.android.ui.HERO_FADE_STOPS,
                            startY = size.height * 0.42f,
                            endY = size.height,
                        )
                        onDrawWithContent {
                            drawContent()
                            drawRect(brush = fadeBrush, blendMode = BlendMode.DstIn)
                        }
                    },
            ) {
                if (heroReq != null) {
                    AsyncImage(
                        model = heroReq,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (collageCoverUrls.size >= 4) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        for (rowIdx in 0 until 2) {
                            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                for (colIdx in 0 until 2) {
                                    val cellUrl = remember(collageCoverUrls, rowIdx, colIdx) {
                                        collageCoverUrls[rowIdx * 2 + colIdx].artworkAt(CARD_ART_PX)
                                    }
                                    val cellReq = rememberArtworkRequest(cellUrl, 540, 540)
                                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                                        if (cellReq != null) {
                                            AsyncImage(
                                                model = cellReq,
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(secondaryFill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.MusicNote,
                            contentDescription = null,
                            tint = secondaryText,
                            modifier = Modifier.size(64.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(topInset + 48.dp)
                        .align(Alignment.TopCenter)
                        .background(
                            dev.sonata.android.ui.smoothScrimBrush(
                                from = Color.Black.copy(alpha = 0.54f),
                                to = Color.Black.copy(alpha = 0f),
                            ),
                        ),
                )
            }
        } else {
            // Centered framed square sleeve or 2x2 collage with rounded corners and soft elevation shadow
            Box(
                modifier = Modifier
                    .size(sleeveSize)
                    .shadow(elevation = 18.dp, shape = BasicSleeveShape, clip = false)
                    .clip(BasicSleeveShape)
                    .background(secondaryFill)
                    .border(0.5.dp, tokens.cardStroke, BasicSleeveShape),
                contentAlignment = Alignment.Center,
            ) {
                if (heroReq != null) {
                    AsyncImage(
                        model = heroReq,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (collageCoverUrls.size >= 4) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        for (rowIdx in 0 until 2) {
                            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                for (colIdx in 0 until 2) {
                                    val cellUrl = remember(collageCoverUrls, rowIdx, colIdx) {
                                        collageCoverUrls[rowIdx * 2 + colIdx].artworkAt(CARD_ART_PX)
                                    }
                                    val cellReq = rememberArtworkRequest(cellUrl, 360, 360)
                                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                                        if (cellReq != null) {
                                            AsyncImage(
                                                model = cellReq,
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Icon(
                        imageVector = SonataIcons.MusicNote,
                        contentDescription = null,
                        tint = secondaryText,
                        modifier = Modifier.size(56.dp),
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PAGE_GUTTER),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.25).sp,
                ),
                color = primaryText,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.5.sp,
                        fontWeight = if (onOpenArtist != null) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = if (onOpenArtist != null) primaryText.copy(alpha = 0.88f) else secondaryText,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (onOpenArtist != null) {
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onOpenArtist)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    } else {
                        Modifier
                    },
                )
            }

            val metaParts = listOfNotNull(
                kindLabel?.takeIf { it.isNotBlank() },
                year?.takeIf { it.isNotBlank() },
                if (trackCount > 0) dev.sonata.android.ui.i18n.LocalSonataStrings.current.tracksCount(trackCount) else null,
            )
            if (metaParts.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = metaParts.joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = secondaryText,
                    textAlign = TextAlign.Center,
                )
            }

            Spacer(Modifier.height(20.dp))

            // Spacious centered action row: [Shuffle Circle] [Wide White Pill Play] [+ Add/Sync Circle]
            val haptics = LocalHapticFeedback.current
            val buttonHeight = 50.dp
            val iconButtonSize = BasicReleaseSideButton
            val shuffleInactiveTint = secondaryText
            val shuffleActiveBg = if (tokens.isDark) Color.White.copy(alpha = 0.12f) else Color.Black
            val shuffleActiveBorder = if (tokens.isDark) Color.White.copy(alpha = 0.36f) else Color.Black
            Row(
                modifier = Modifier
                    .widthIn(max = BasicReleaseActionsMaxWidth)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(BasicReleaseActionGap, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                Box(
                    modifier = Modifier
                        .size(iconButtonSize)
                        .then(
                            if (isShuffleEnabled && tokens.isDark) {
                                Modifier.drawBehind {
                                    val glowRadius = size.maxDimension * 0.64f
                                    drawCircle(
                                        brush = Brush.radialGradient(
                                            0f to Color.White.copy(alpha = 0.07f),
                                            0.55f to Color.White.copy(alpha = 0.03f),
                                            1f to Color.Transparent,
                                            center = center,
                                            radius = glowRadius,
                                        ),
                                        radius = glowRadius,
                                    )
                                }
                            } else {
                                Modifier
                            },
                        )
                        .clip(CircleShape)
                        .background(if (isShuffleEnabled) shuffleActiveBg else secondaryFill)
                        .then(
                            if (isShuffleEnabled) {
                                Modifier.border(0.85.dp, shuffleActiveBorder, CircleShape)
                            } else {
                                Modifier.border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), CircleShape)
                            },
                        )
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleShuffle()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.Shuffle,
                        contentDescription = strings.shuffle,
                        tint = if (isShuffleEnabled) Color.White else shuffleInactiveTint,
                        modifier = Modifier.size(20.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(buttonHeight)
                        .shadow(
                            elevation = if (tokens.isDark) 8.dp else 4.dp,
                            shape = CircleShape,
                            clip = false,
                            ambientColor = tokens.glassShadowColor,
                            spotColor = tokens.glassShadowColor,
                        )
                        .clip(CircleShape)
                        .background(primaryFill)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onPlayAll()
                        }
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = SonataIcons.Play,
                        contentDescription = null,
                        tint = primaryContent,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = strings.play,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = primaryContent,
                        maxLines = 1,
                    )
                }

                if (onToggleSaveToLibrary != null) {
                    Box(
                        modifier = Modifier
                            .size(iconButtonSize)
                            .clip(CircleShape)
                            .background(if (isSavedInLibrary) shuffleActiveBg else secondaryFill)
                            .border(
                                if (isSavedInLibrary) 0.85.dp else 0.5.dp,
                                if (isSavedInLibrary) shuffleActiveBorder else tokens.cardStroke.copy(alpha = 0.65f),
                                CircleShape,
                            )
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleSaveToLibrary()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isSavedInLibrary) SonataIcons.HeartFilled else SonataIcons.Heart,
                            contentDescription = if (isSavedInLibrary) strings.removeFromLibrary else strings.addToLibrary,
                            tint = if (isSavedInLibrary) Color.White else primaryText,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                if (onDownloadAll != null) {
                    Box(
                        modifier = Modifier
                            .size(iconButtonSize)
                            .clip(CircleShape)
                            .background(secondaryFill)
                            .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), CircleShape)
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onDownloadAll()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        when {
                            isDownloading -> CircularProgressIndicator(
                                color = primaryText,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(19.dp),
                            )
                            isSynced || allDownloaded -> Icon(
                                imageVector = SonataIcons.Check,
                                contentDescription = if (isSynced) strings.removePlaylistDownloads else strings.downloaded,
                                tint = primaryText,
                                modifier = Modifier.size(21.dp),
                            )
                            else -> Icon(
                                imageVector = SonataIcons.Add,
                                contentDescription = strings.downloadAll,
                                tint = primaryText,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Artist Profile Hero for Basic theme:
 * Full-bleed edge-to-edge artist portrait dissolving cleanly into pure black/white,
 * centered bold artist name, and 52dp / 70dp / 52dp circular action row.
 */
@Composable
fun BasicArtistHeroHeader(
    artist: ArtistScreenData,
    heroUrl: String?,
    statusTop: Dp,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onToggleSubscribe: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val config = LocalConfiguration.current
    val isLandscape = config.screenWidthDp > config.screenHeightDp
    val photoHeight = if (isLandscape) {
        (config.screenHeightDp * 0.46f).coerceIn(220f, 320f).dp
    } else {
        (config.screenWidthDp * 0.88f).coerceIn(280f, 440f).dp
    }
    val bgColor = if (tokens.isDark) BasicPalette.DarkBackground else BasicPalette.LightBackground
    val primaryFill = if (tokens.isDark) Color.White else Color.Black
    val primaryContent = if (tokens.isDark) Color.Black else Color.White
    val secondaryFill = if (tokens.isDark) BasicPalette.DarkSurfaceVariant else BasicPalette.LightSurfaceVariant
    val primaryText = if (tokens.isDark) Color.White else Color.Black
    val secondaryText = if (tokens.isDark) BasicPalette.DarkOnSurfaceVariant else BasicPalette.LightOnSurfaceVariant
    val heroReq = rememberArtworkRequest(heroUrl?.artworkAt(HEADER_ART_PX), 1080, 1080)

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(photoHeight + statusTop),
        ) {
            if (heroReq != null) {
                AsyncImage(
                    model = heroReq,
                    contentDescription = artist.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(secondaryFill),
                )
            }
            // Top subtle status-bar scrim + bottom dissolve into pure Basic canvas
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(statusTop + 48.dp)
                    .align(Alignment.TopCenter)
                    .background(
                        dev.sonata.android.ui.smoothScrimBrush(
                            from = Color.Black.copy(alpha = 0.54f),
                            to = Color.Black.copy(alpha = 0f),
                        ),
                    ),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.55f)
                    .align(Alignment.BottomCenter)
                    .background(
                        dev.sonata.android.ui.smoothScrimBrush(
                            from = bgColor.copy(alpha = 0f),
                            to = bgColor,
                        ),
                    ),
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = artist.name,
                    style = MaterialTheme.typography.displayLarge.copy(
                        fontSize = 34.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.5).sp,
                    ),
                    color = primaryText,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val caption = artist.monthlyListeners ?: artist.subscriberText
                if (!caption.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = caption,
                        style = MaterialTheme.typography.bodyMedium,
                        color = secondaryText,
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Artist Action Cluster: [Shuffle 52dp] [Wide Play Pill 50dp] + clear Follow/Following toggle pill
        val haptics = LocalHapticFeedback.current
        val artistStrings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PAGE_GUTTER),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier
                    .widthIn(max = BasicReleaseActionsMaxWidth)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(BasicReleaseActionGap, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(BasicArtistSideButton)
                        .clip(CircleShape)
                        .background(secondaryFill)
                        .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), CircleShape)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onShuffle()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.Shuffle,
                        contentDescription = artistStrings.shuffle,
                        tint = primaryText,
                        modifier = Modifier.size(21.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .shadow(
                            elevation = if (tokens.isDark) 8.dp else 4.dp,
                            shape = CircleShape,
                            clip = false,
                            ambientColor = tokens.glassShadowColor,
                            spotColor = tokens.glassShadowColor,
                        )
                        .clip(CircleShape)
                        .background(primaryFill)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onPlay()
                        }
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = SonataIcons.Play,
                        contentDescription = null,
                        tint = primaryContent,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = artistStrings.play,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = primaryContent,
                        maxLines = 1,
                    )
                }
            }

            // Clear single Follow / Following toggle pill
            val isFollowing = artist.isSubscribed
            val followFill = when {
                isFollowing && tokens.isDark -> Color.White.copy(alpha = 0.14f)
                isFollowing -> Color.Black
                else -> secondaryFill
            }
            val followBorder = when {
                isFollowing && tokens.isDark -> Color.White.copy(alpha = 0.38f)
                isFollowing -> Color.Black
                else -> tokens.cardStroke
            }
            val followContent = when {
                isFollowing -> Color.White
                else -> primaryText
            }
            Row(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .background(followFill)
                    .border(if (isFollowing) 0.9.dp else 0.5.dp, if (isFollowing) followBorder else tokens.cardStroke.copy(alpha = 0.65f), CircleShape)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleSubscribe()
                    }
                    .padding(horizontal = 20.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (isFollowing) SonataIcons.Check else SonataIcons.Add,
                    contentDescription = null,
                    tint = followContent,
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    text = if (isFollowing) artistStrings.following else artistStrings.follow,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = followContent,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

// ---- Duotone Color Matrix ---------------------------------------------------

private class BasicMoodTone(
    val stripe: Color,
    val placeholder: Color,
    val duotone: ColorFilter,
)

private fun buildBasicMoodTone(title: String, accentColor: Color? = null): BasicMoodTone {
    val base = accentColor ?: when ((title.hashCode() and Int.MAX_VALUE) % 8) {
        0 -> Color(0xFFCC6A55)
        1 -> Color(0xFFC07A92)
        2 -> Color(0xFF9C8AC0)
        3 -> Color(0xFF8090C8)
        4 -> Color(0xFFD0A060)
        5 -> Color(0xFF6A88B0)
        6 -> Color(0xFF68A088)
        else -> Color(0xFFB5786A)
    }
    val stripe = lerp(base, Color.Black, 0.08f)
    val shadow = lerp(base, Color.Black, 0.68f)
    val highlight = lerp(base, Color.White, 0.32f)
    return BasicMoodTone(
        stripe = stripe,
        placeholder = lerp(shadow, highlight, 0.45f),
        duotone = basicDuotoneFilter(shadow, highlight),
    )
}

private fun basicDuotoneFilter(shadow: Color, highlight: Color): ColorFilter {
    fun channel(from: Float, to: Float): FloatArray {
        val span = to - from
        return floatArrayOf(span * 0.299f, span * 0.587f, span * 0.114f, 0f, from * 255f)
    }
    return ColorFilter.colorMatrix(
        ColorMatrix(
            channel(shadow.red, highlight.red) +
                channel(shadow.green, highlight.green) +
                channel(shadow.blue, highlight.blue) +
                floatArrayOf(0f, 0f, 0f, 1f, 0f),
        ),
    )
}
