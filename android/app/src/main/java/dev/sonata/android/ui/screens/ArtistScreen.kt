/*
 * Clean-room Sonata full-screen Artist profile page.
 *
 * Presents a full-bleed artist hero fading smoothly into a dark neutral wash,
 * floating Liquid Glass top chrome, Shuffle / Play / Subscribe action bar,
 * Latest Release spotlight, Top Songs, Albums & Singles shelf, and Similar
 * Artists shelf — all kept strictly in-app with zero external redirects.
 */
package dev.sonata.android.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.LocalAppBackdrop
import dev.sonata.android.LocalLiquidGlassEnabled
import dev.sonata.android.LocalReduceDynamicBlur
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.isGlassSupported
import dev.sonata.android.sonataThemeGlassButton
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.HEADER_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.ShimmerBox
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataShimmerHost
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.components.ScrollActivityTracker
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.rememberArtworkPalette
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.sonataGlassSurface
import dev.sonata.android.ui.themes.crimson.CrimsonArtistScreen
import dev.sonata.android.ui.themes.material3.Material3ArtistScreen
import kotlinx.coroutines.flow.distinctUntilChanged
import uniffi.sonata_android.AndroidTrack

@Immutable
data class ArtistReleaseItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val year: String? = null,
    val kindLabel: String = "Album",
    val thumbnailUrl: String? = null,
    val isSaved: Boolean = false,
)

@Immutable
data class ArtistSimilarItem(
    val id: String,
    val name: String,
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
)

@Immutable
data class ArtistTrackItem(
    val track: AndroidTrack,
    val isExplicit: Boolean = false,
    val isDownloaded: Boolean = false,
)

@Immutable
data class ArtistScreenData(
    val id: String,
    val name: String,
    val subscriberText: String? = null,
    val monthlyListeners: String? = null,
    val aboutBio: String? = null,
    val avatarUrl: String? = null,
    val isSubscribed: Boolean = false,
    val latestRelease: ArtistReleaseItem? = null,
    val topSongs: List<ArtistTrackItem> = emptyList(),
    val albums: List<ArtistReleaseItem> = emptyList(),
    val singles: List<ArtistReleaseItem> = emptyList(),
    val similarArtists: List<ArtistSimilarItem> = emptyList(),
)

/**
 * Full-screen Artist profile page with full-bleed hero artwork, floating Liquid Glass
 * navigation chrome, Play/Shuffle/Subscribe actions, Latest Release, Top Songs,
 * Albums & Singles, and Similar Artists shelves.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ArtistScreen(
    artist: ArtistScreenData?,
    loading: Boolean = false,
    activeTrackId: String? = null,
    userAvatarUrl: String? = null,
    contentBottomPadding: PaddingValues = PaddingValues(bottom = 120.dp),
    onBack: () -> Unit,
    onShareArtist: (ArtistScreenData) -> Unit = {},
    onAvatarClick: () -> Unit = {},
    onPlayTopSongs: (ArtistScreenData) -> Unit = {},
    onShuffleTopSongs: (ArtistScreenData) -> Unit = {},
    onToggleSubscribe: (ArtistScreenData) -> Unit = {},
    onOpenRelease: (ArtistReleaseItem) -> Unit = {},
    onSaveRelease: (ArtistReleaseItem) -> Unit = {},
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit = { _, _ -> },
    onTrackOptions: (AndroidTrack, Rect?) -> Unit = { _, _ -> },
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit = { _, _, _ -> },
    onReleaseLongClick: (ArtistReleaseItem, Rect?) -> Unit = { _, _ -> },
    onOpenAllTopSongs: (ArtistScreenData) -> Unit = {},
    onOpenSimilarArtist: (ArtistSimilarItem) -> Unit = {},
    backdrop: LayerBackdrop? = null,
    artworkTintedPages: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val statusTop = rememberSafeTopInset()
    val themeTokens = LocalLunariaColors.current
    when (themeTokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> {
            CrimsonArtistScreen(
                artist = artist,
                loading = loading,
                activeTrackId = activeTrackId,
                userAvatarUrl = userAvatarUrl,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack,
                onShareArtist = onShareArtist,
                onAvatarClick = onAvatarClick,
                onPlayTopSongs = onPlayTopSongs,
                onShuffleTopSongs = onShuffleTopSongs,
                onToggleSubscribe = onToggleSubscribe,
                onOpenRelease = onOpenRelease,
                onPlayTrack = onPlayTrack,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                onOpenSimilarArtist = onOpenSimilarArtist,
                backdrop = backdrop,
                modifier = modifier,
            )
            return
        }
        DesignTheme.MATERIAL_3 -> {
            Material3ArtistScreen(
                artist = artist,
                loading = loading,
                activeTrackId = activeTrackId,
                userAvatarUrl = userAvatarUrl,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack,
                onShareArtist = onShareArtist,
                onAvatarClick = onAvatarClick,
                onPlayTopSongs = onPlayTopSongs,
                onShuffleTopSongs = onShuffleTopSongs,
                onToggleSubscribe = onToggleSubscribe,
                onOpenRelease = onOpenRelease,
                onPlayTrack = onPlayTrack,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                onOpenSimilarArtist = onOpenSimilarArtist,
                backdrop = backdrop,
                modifier = modifier,
            )
            return
        }
        DesignTheme.BASIC -> Unit
    }
    val useArtworkTint = artworkTintedPages && !themeTokens.isBasic
    val resolvedHeroUrl = remember(artist) {
        artist?.avatarUrl?.takeIf { it.isNotBlank() }
            ?: artist?.latestRelease?.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: artist?.albums?.firstOrNull()?.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: artist?.topSongs?.firstOrNull()?.track?.thumbnailUrl
    }
    val rawPalette = rememberArtworkPalette(
        artworkUrl = if (useArtworkTint) resolvedHeroUrl else null,
        dark = themeTokens.isDark,
        artPx = HEADER_ART_PX,
    )
    val palette = remember(rawPalette, themeTokens.designTheme, themeTokens.isDark, useArtworkTint) {
        if (!useArtworkTint) {
            rawPalette.copy(
                background = themeTokens.eclipseBase,
                wash = themeTokens.eclipseSurface,
                elevated = themeTokens.eclipseCard,
                accent = themeTokens.petalLavender,
                onBackground = themeTokens.onSurfacePrimary,
                onBackgroundVariant = themeTokens.onSurfaceSecondary,
                divider = themeTokens.cardStroke,
            )
        } else if (!themeTokens.isDark) {
            val baseTarget = themeTokens.eclipseBase
            val washTarget = themeTokens.eclipseSurface
            val cardTarget = themeTokens.eclipseCard
            rawPalette.copy(
                background = androidx.compose.ui.graphics.lerp(rawPalette.background, baseTarget, 0.80f),
                wash = androidx.compose.ui.graphics.lerp(rawPalette.wash, washTarget, 0.72f),
                elevated = androidx.compose.ui.graphics.lerp(rawPalette.elevated, cardTarget, 0.78f),
                accent = themeTokens.petalLavender,
                onBackground = themeTokens.onSurfacePrimary,
                onBackgroundVariant = themeTokens.onSurfaceSecondary,
                divider = themeTokens.cardStroke,
            )
        } else {
            val baseTarget = themeTokens.eclipseBase
            val washTarget = themeTokens.eclipseSurface
            rawPalette.copy(
                background = androidx.compose.ui.graphics.lerp(rawPalette.background, baseTarget, 0.65f),
                wash = androidx.compose.ui.graphics.lerp(rawPalette.wash, washTarget, 0.50f),
                accent = themeTokens.petalLavender,
                onBackground = themeTokens.onSurfacePrimary,
                onBackgroundVariant = themeTokens.onSurfaceSecondary,
                divider = themeTokens.cardStroke,
            )
        }
    }
    val moodyWash = palette.wash
    val artistBgBrush = remember(moodyWash, palette.background, themeTokens.eclipseBase, useArtworkTint) {
        if (!useArtworkTint) {
            Brush.verticalGradient(listOf(themeTokens.eclipseBase, themeTokens.eclipseBase))
        } else {
            Brush.verticalGradient(
                0f to moodyWash,
                0.48f to palette.background,
                1f to themeTokens.eclipseBase,
            )
        }
    }
    val paintArtistBackdrop: ContentDrawScope.() -> Unit = remember(artistBgBrush) {
        {
            drawRect(brush = artistBgBrush)
            drawContent()
        }
    }
    val artistBackdrop = backdrop ?: rememberLayerBackdrop(onDraw = paintArtistBackdrop)
    val showSkeleton = loading && (
        artist == null || (
            artist.topSongs.isEmpty() &&
                artist.albums.isEmpty() &&
                artist.singles.isEmpty() &&
                artist.latestRelease == null
            )
        )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(artistBgBrush),
    ) {
        if (showSkeleton) {
            ArtistLoadingSkeleton(
                artistName = artist?.name,
                heroUrl = resolvedHeroUrl,
                statusTop = statusTop,
                moodyWash = moodyWash,
                bottomPadding = contentBottomPadding.calculateBottomPadding() + 24.dp,
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(artistBackdrop),
            )
        } else if (artist != null) {
            val allTracks = remember(artist.topSongs) { artist.topSongs.map { it.track } }
            val songColumns = remember(artist.topSongs) { artist.topSongs.chunked(4) }
            val artistListState = rememberLazyListState()
            val songsListState = rememberLazyListState()
            val snapFling = rememberSnapFlingBehavior(lazyListState = songsListState)
            LaunchedEffect(artistListState) {
                var active = false
                try {
                    snapshotFlow { artistListState.isScrollInProgress }
                        .distinctUntilChanged()
                        .collect { scrolling ->
                            if (scrolling != active) {
                                active = scrolling
                                ScrollActivityTracker.setScrolling(scrolling)
                            }
                        }
                } finally {
                    if (active) ScrollActivityTracker.setScrolling(false)
                }
            }
            val screenWidth = LocalConfiguration.current.screenWidthDp.dp
            val columnWidth = when {
                screenWidth >= 900.dp -> ((screenWidth - PAGE_GUTTER * 2 - 24.dp) / 3f).coerceIn(270.dp, 340.dp)
                screenWidth >= 600.dp -> ((screenWidth - PAGE_GUTTER * 2 - 12.dp) / 2f).coerceIn(265.dp, 360.dp)
                else -> (screenWidth - 44.dp).coerceIn(272.dp, 360.dp)
            }

            LazyColumn(
                state = artistListState,
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(artistBackdrop),
                contentPadding = PaddingValues(
                    bottom = contentBottomPadding.calculateBottomPadding() + 28.dp,
                ),
            ) {
                // Full-bleed artist hero (monochrome editorial overhaul in Basic; atmospheric wash in Violet/Moonflower)
                item(key = "hero_${artist.id}", contentType = "artist_hero") {
                    if (themeTokens.isBasic) {
                        BasicArtistHeroHeader(
                            artist = artist,
                            heroUrl = resolvedHeroUrl,
                            statusTop = statusTop,
                            onPlay = { onPlayTopSongs(artist) },
                            onShuffle = { onShuffleTopSongs(artist) },
                            onToggleSubscribe = { onToggleSubscribe(artist) },
                        )
                    } else {
                        ArtistHeroHeader(
                            artist = artist,
                            heroUrl = resolvedHeroUrl,
                            moodyWash = moodyWash,
                            statusTop = statusTop,
                            onPlay = { onPlayTopSongs(artist) },
                            onShuffle = { onShuffleTopSongs(artist) },
                            onToggleSubscribe = { onToggleSubscribe(artist) },
                        )
                    }
                }

                // Sculpted Tinted Latest Release spotlight card (centered & width-capped on tablets)
                artist.latestRelease?.let { release ->
                    item(key = "latest_${release.id}", contentType = "artist_latest_release") {
                        Spacer(Modifier.height(14.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER),
                            contentAlignment = Alignment.Center,
                        ) {
                            LatestReleaseCard(
                                release = release,
                                washColor = moodyWash,
                                onClick = { onOpenRelease(release) },
                                onLongClick = { bounds -> onReleaseLongClick(release, bounds) },
                                onSaveClick = { onSaveRelease(release) },
                                modifier = Modifier
                                    .widthIn(max = 560.dp)
                                    .fillMaxWidth(),
                            )
                        }
                    }
                }

                // Popular tracks horizontal 4-row paging columns with circular Play button
                if (artist.topSongs.isNotEmpty()) {
                    item(key = "top_songs_${artist.id}", contentType = "artist_top_songs") {
                        Spacer(Modifier.height(22.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable(enabled = artist.topSongs.size > 4) {
                                        onOpenAllTopSongs(artist)
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                                Text(
                                    text = strings.topSongs,
                                    style = MaterialTheme.typography.titleLarge.copy(
                                        fontSize = 22.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = (-0.3).sp,
                                    ),
                                    color = MaterialTheme.colorScheme.onBackground,
                                )
                                Spacer(Modifier.width(4.dp))
                                Icon(
                                    imageVector = SonataIcons.ChevronRight,
                                    contentDescription = strings.seeAll,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            // Keep in-scroll Play button free of artistBackdrop sampling to avoid RenderNode cycles.
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .shadow(
                                        elevation = 6.dp,
                                        shape = CircleShape,
                                        clip = false,
                                        ambientColor = themeTokens.glassShadowColor,
                                        spotColor = themeTokens.glassShadowColor,
                                    )
                                    .sonataGlassSurface(
                                        shape = CircleShape,
                                        liveBackdrop = false,
                                        tintOverride = themeTokens.petalLavender.copy(alpha = 0.22f),
                                        accentGlow = true,
                                    )
                                    .clip(CircleShape)
                                    .clickable { onPlayTopSongs(artist) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = SonataIcons.Play,
                                    contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.playPopularTracks,
                                    tint = themeTokens.onSurfacePrimary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        LazyRow(
                            state = songsListState,
                            flingBehavior = snapFling,
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            itemsIndexed(
                                items = songColumns,
                                key = { colIdx, col -> "song_col_${colIdx}_${col.firstOrNull()?.track?.id.orEmpty()}" },
                                contentType = { _, _ -> "artist_song_column" },
                            ) { colIdx, columnTracks ->
                                Column(
                                    modifier = Modifier.width(columnWidth),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    columnTracks.forEachIndexed { rowIdx, item ->
                                        val trackNumber = colIdx * 4 + rowIdx + 1
                                        ArtistSongRow(
                                            item = item,
                                            trackNumber = trackNumber,
                                            isActive = item.track.id == activeTrackId,
                                            onClick = { onPlayTrack(item.track, allTracks) },
                                            onLongClick = { bounds -> onTrackLongClick(item.track, trackNumber, bounds) },
                                            onOptionsClick = { bounds -> onTrackOptions(item.track, bounds) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Albums shelf
                if (artist.albums.isNotEmpty()) {
                    item(key = "albums_${artist.id}", contentType = "artist_albums") {
                        Spacer(Modifier.height(24.dp))
                        SectionHeaderRow(title = dev.sonata.android.ui.i18n.LocalSonataStrings.current.albums, showChevron = true)
                        ReleaseHorizontalShelf(
                            releases = artist.albums,
                            onReleaseClick = onOpenRelease,
                            onReleaseLongClick = onReleaseLongClick,
                        )
                    }
                }

                // Singles & EPs shelf
                if (artist.singles.isNotEmpty()) {
                    item(key = "singles_${artist.id}", contentType = "artist_singles") {
                        Spacer(Modifier.height(24.dp))
                        SectionHeaderRow(title = dev.sonata.android.ui.i18n.LocalSonataStrings.current.releases, showChevron = true)
                        ReleaseHorizontalShelf(
                            releases = artist.singles,
                            onReleaseClick = onOpenRelease,
                            onReleaseLongClick = onReleaseLongClick,
                        )
                    }
                }

                // Similar Artists shelf
                if (artist.similarArtists.isNotEmpty()) {
                    item(key = "similar_${artist.id}", contentType = "artist_similar") {
                        Spacer(Modifier.height(24.dp))
                        SectionHeaderRow(title = dev.sonata.android.ui.i18n.LocalSonataStrings.current.similarArtists, showChevron = true)
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            itemsIndexed(
                                items = artist.similarArtists,
                                key = { index, item -> "similar_${index}_${item.id}" },
                                contentType = { _, _ -> "similar_artist" },
                            ) { _, similar ->
                                SimilarArtistCard(
                                    artist = similar,
                                    onClick = { onOpenSimilarArtist(similar) },
                                )
                            }
                        }
                    }
                }

                // About Artist section with expandable More/Less toggle & stats pills
                val hasAboutSection = !artist.aboutBio.isNullOrBlank() ||
                    !artist.subscriberText.isNullOrBlank() ||
                    !artist.monthlyListeners.isNullOrBlank()
                if (hasAboutSection) {
                    item(key = "about_${artist.id}", contentType = "artist_about") {
                        Spacer(Modifier.height(26.dp))
                        AboutArtistSection(
                            artistName = artist.name,
                            bio = artist.aboutBio,
                            subscriberText = artist.subscriberText,
                            monthlyListeners = artist.monthlyListeners,
                        )
                    }
                }
            }
        }

        // Top floating Liquid Glass bar (sibling outside artistBackdrop — never creates a RenderNode cycle)
        CompositionLocalProvider(LocalAppBackdrop provides artistBackdrop) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = statusTop + 8.dp, start = PAGE_GUTTER, end = PAGE_GUTTER),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val backLabel = dev.sonata.android.ui.i18n.LocalSonataStrings.current.back
                FloatingTopCircleButton(
                    onClick = onBack,
                    contentDescription = backLabel,
                ) {
                    Icon(
                        imageVector = SonataIcons.ChevronLeft,
                        contentDescription = backLabel,
                        tint = themeTokens.onSurfacePrimary,
                        modifier = Modifier.size(22.dp),
                    )
                }

                if (artist != null) {
                    FloatingShareAndAvatarPill(
                        userAvatarUrl = userAvatarUrl,
                        onShareClick = { onShareArtist(artist) },
                        onAvatarClick = onAvatarClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun ArtistHeroHeader(
    artist: ArtistScreenData,
    heroUrl: String?,
    moodyWash: Color,
    statusTop: androidx.compose.ui.unit.Dp,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onToggleSubscribe: () -> Unit,
) {
    val heroHeight = 336.dp + statusTop
    val heroReq = rememberArtworkRequest(
        url = heroUrl.artworkAt(HEADER_ART_PX),
        widthPx = HEADER_ART_PX,
        heightPx = HEADER_ART_PX,
    )
    // Local hero-only backdrop so Shuffle & Star buttons can sample the hero artwork
    // as a sibling overlay without forming a RenderNode cycle inside artistBackdrop.
    val heroBackdrop = rememberLayerBackdrop()
    val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
    val heroTopVignetteBrush = remember {
        dev.sonata.android.ui.smoothScrimBrush(
            from = Color.Black.copy(alpha = 0.32f),
            to = Color.Black.copy(alpha = 0f),
            endFraction = 0.30f,
        )
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(heroHeight),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(heroBackdrop),
        ) {
            if (heroReq != null) {
                // Layer 1: Softly blurred lower tail that dissolves smoothly to transparent before hero bottom.
                AsyncImage(
                    model = heroReq,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .blur(26.dp, BlurredEdgeTreatment.Unbounded)
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithCache {
                            val blurFadeBrush = Brush.verticalGradient(
                                colorStops = arrayOf(
                                    0.00f to Color.Black.copy(alpha = 0f),
                                    0.24f to Color.Black.copy(alpha = 0f),
                                    0.46f to Color.Black.copy(alpha = 0.92f),
                                    0.74f to Color.Black.copy(alpha = 0.54f),
                                    0.90f to Color.Black.copy(alpha = 0.16f),
                                    0.98f to Color.Black.copy(alpha = 0f),
                                    1.00f to Color.Black.copy(alpha = 0f),
                                ),
                                startY = 0f,
                                endY = size.height,
                            )
                            onDrawWithContent {
                                drawContent()
                                drawRect(brush = blurFadeBrush, blendMode = BlendMode.DstIn)
                            }
                        },
                )

                // Layer 2: Crisp upper artist portrait blending organically into the blurred transition layer.
                AsyncImage(
                    model = heroReq,
                    contentDescription = artist.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithCache {
                            val crispFadeBrush = Brush.verticalGradient(
                                colorStops = arrayOf(
                                    0.00f to Color.Black,
                                    0.30f to Color.Black,
                                    0.54f to Color.Black.copy(alpha = 0.45f),
                                    0.72f to Color.Black.copy(alpha = 0f),
                                    1.00f to Color.Black.copy(alpha = 0f),
                                ),
                                startY = 0f,
                                endY = size.height,
                            )
                            onDrawWithContent {
                                drawContent()
                                drawRect(brush = crispFadeBrush, blendMode = BlendMode.DstIn)
                            }
                        },
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            dev.sonata.android.ui.smoothScrimBrush(
                                from = moodyWash.copy(alpha = 0.65f),
                                to = moodyWash.copy(alpha = 0f),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.Person,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.25f),
                        modifier = Modifier.size(96.dp),
                    )
                }
            }

            // Soft top vignette for chrome legibility only (never puts a hard cutoff line at bottom)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(heroTopVignetteBrush),
            )
        }

        val themeTokens = LocalLunariaColors.current
        val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
        val releaseCount = artist.albums.size + artist.singles.size
        val summaryLine = remember(artist.topSongs.size, releaseCount, strings) {
            buildList {
                if (artist.topSongs.isNotEmpty()) add(strings.tracksCount(artist.topSongs.size))
                if (releaseCount > 0) add(strings.releasesCount(releaseCount))
            }.joinToString(" • ")
        }
        val listenersLine = artist.monthlyListeners?.takeIf { it.isNotBlank() }
            ?: artist.subscriberText?.takeIf { it.isNotBlank() }
        val heroTitleColor = if (themeTokens.isDark) Color.White else themeTokens.onSurfacePrimary
        val heroSubColor = if (themeTokens.isDark) Color.White.copy(alpha = 0.84f) else themeTokens.onSurfacePrimary.copy(alpha = 0.82f)
        val buttonTint = themeTokens.onSurfacePrimary
        val playTint = if (themeTokens.isDark) themeTokens.glassTint.copy(alpha = 0.62f) else Color.White.copy(alpha = 0.78f)
        val playFallback = if (themeTokens.isDark) themeTokens.eclipseCard else Color.White

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = PAGE_GUTTER, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = artist.name,
                style = MaterialTheme.typography.headlineLarge.copy(
                    fontSize = 34.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.8).sp,
                ),
                color = heroTitleColor,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            listenersLine?.let { subs ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = subs,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = heroSubColor,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (summaryLine.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = summaryLine,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = themeTokens.petalLavender,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(16.dp))

            CompositionLocalProvider(LocalAppBackdrop provides heroBackdrop) {
                Row(
                    modifier = Modifier
                        .widthIn(max = 380.dp)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Circular Liquid Glass Shuffle button
                    Box(
                        modifier = Modifier
                            .size(50.dp)
                            .sonataThemeGlassButton(
                                shape = CircleShape,
                                fallbackColor = themeTokens.eclipseSurface,
                            )
                            .clickable(onClick = onShuffle),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.Shuffle,
                            contentDescription = strings.shuffle,
                            tint = buttonTint,
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    // Primary Liquid Glass Pill Play button
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .sonataThemeGlassButton(
                                shape = CircleShape,
                                surfaceTint = playTint,
                                fallbackColor = playFallback,
                                shadowElevation = 12.dp,
                            )
                            .clickable(onClick = onPlay),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = SonataIcons.Play,
                                contentDescription = null,
                                tint = buttonTint,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = strings.play,
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontSize = 15.5.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = buttonTint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // Single Follow / Following toggle pill button
                    val followCd = if (artist.isSubscribed) {
                        strings.unfollowArtistCd(artist.name)
                    } else {
                        strings.followArtistCd(artist.name)
                    }
                    val subTint = if (artist.isSubscribed) {
                        themeTokens.petalLavender.copy(alpha = 0.24f)
                    } else {
                        null
                    }
                    Row(
                        modifier = Modifier
                            .height(50.dp)
                            .sonataThemeGlassButton(
                                shape = CircleShape,
                                surfaceTint = subTint,
                                fallbackColor = if (artist.isSubscribed) {
                                    themeTokens.petalLavender.copy(alpha = 0.22f)
                                } else {
                                    themeTokens.eclipseSurface
                                },
                            )
                            .then(
                                if (artist.isSubscribed) {
                                    Modifier.border(1.dp, themeTokens.petalLavender.copy(alpha = 0.72f), CircleShape)
                                } else {
                                    Modifier
                                },
                            )
                            .semantics { contentDescription = followCd }
                            .clickable(onClick = onToggleSubscribe)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = if (artist.isSubscribed) SonataIcons.Check else SonataIcons.Add,
                            contentDescription = null,
                            tint = if (artist.isSubscribed) themeTokens.petalLavender else buttonTint,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = if (artist.isSubscribed) strings.following else strings.follow,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = if (artist.isSubscribed) themeTokens.petalLavender else buttonTint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LatestReleaseCard(
    release: ArtistReleaseItem,
    washColor: Color = Color(0xFF242428),
    onClick: () -> Unit,
    onLongClick: (Rect?) -> Unit = {},
    onSaveClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val themeTokens = LocalLunariaColors.current
    val coverReq = rememberArtworkRequest(
        url = release.thumbnailUrl.artworkAt(CARD_ART_PX),
        widthPx = CARD_ART_PX,
        heightPx = CARD_ART_PX,
    )
    val haptics = LocalHapticFeedback.current
    val cardBounds = rememberLayoutBoundsHolder()
    val cardShape = remember { RoundedCornerShape(26.dp) }
    val cardSurface = MaterialTheme.colorScheme.surface
    val cardVariant = MaterialTheme.colorScheme.surfaceVariant
    val cardBg = remember(washColor, cardSurface, cardVariant) {
        Brush.horizontalGradient(
            0f to androidx.compose.ui.graphics.lerp(washColor, cardSurface, 0.34f),
            1f to cardVariant,
        )
    }

    val containerModifier = modifier
        .onGloballyPositioned { cardBounds.coordinates = it }
        .clip(cardShape)
        .background(cardBg)
        .border(0.75.dp, themeTokens.cardStroke, cardShape)
        .combinedClickable(
            onClick = onClick,
            onLongClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onLongClick(cardBounds.boundsInRoot())
            },
        )
        .padding(horizontal = 16.dp, vertical = 14.dp)

    Row(
        modifier = containerModifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Tactile layered & subtly tilted album sleeve stack
        Box(
            modifier = Modifier
                .width(120.dp)
                .height(106.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (coverReq != null) {
                Box(
                    modifier = Modifier
                        .offset(x = 22.dp, y = 2.dp)
                        .size(84.dp)
                        .graphicsLayer {
                            rotationZ = 8.0f
                            alpha = 0.48f
                        }
                        .clip(RoundedCornerShape(15.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    AsyncImage(
                        model = coverReq,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .graphicsLayer { rotationZ = -4.5f }
                    .let { mod ->
                        mod.then(
                            Modifier.shadow(
                                elevation = 10.dp,
                                shape = RoundedCornerShape(18.dp),
                                clip = false,
                                ambientColor = themeTokens.glassShadowColor,
                                spotColor = themeTokens.glassShadowColor,
                            ),
                        )
                    }
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(
                        1.dp,
                        themeTokens.glassRimTopLeft,
                        RoundedCornerShape(18.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (coverReq != null) {
                    AsyncImage(
                        model = coverReq,
                        contentDescription = release.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = SonataIcons.MusicNote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
        }

        Spacer(Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(themeTokens.petalLavender),
                )
                Text(
                    text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.latestRelease,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = themeTokens.petalLavender,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = release.title,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.3).sp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = listOfNotNull(
                release.year?.takeIf { it.isNotBlank() },
                release.kindLabel.takeIf { it.isNotBlank() } ?: release.subtitle.takeIf { it.isNotBlank() },
            ).joinToString(" • ")
            if (meta.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.width(8.dp))

        Box(
            modifier = Modifier
                .size(42.dp)
                .shadow(
                    elevation = 8.dp,
                    shape = CircleShape,
                    clip = false,
                    ambientColor = themeTokens.glassShadowColor,
                    spotColor = themeTokens.glassShadowColor,
                )
                .sonataGlassSurface(
                    shape = CircleShape,
                    liveBackdrop = false,
                    tintOverride = themeTokens.glassTint,
                )
                .clip(CircleShape)
                .clickable(onClick = onSaveClick),
            contentAlignment = Alignment.Center,
        ) {
            val saveStrings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
            Icon(
                imageVector = if (release.isSaved) SonataIcons.Check else ArtistPlusIcon,
                contentDescription = if (release.isSaved) saveStrings.saved else saveStrings.addToLibrary,
                tint = themeTokens.onSurfacePrimary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ArtistSongRow(
    item: ArtistTrackItem,
    isActive: Boolean,
    onClick: () -> Unit,
    trackNumber: Int? = null,
    onLongClick: (Rect?) -> Unit = {},
    onOptionsClick: (Rect?) -> Unit,
) {
    val track = item.track
    val haptics = LocalHapticFeedback.current
    val rowBounds = rememberLayoutBoundsHolder()
    val optionsBounds = rememberLayoutBoundsHolder()
    val artReq = rememberArtworkRequest(
        url = track.effectiveArtworkAt(ROW_ART_PX),
        widthPx = ROW_ART_PX,
        heightPx = ROW_ART_PX,
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { rowBounds.coordinates = it }
            .clip(RoundedCornerShape(10.dp))
            .background(if (isActive) MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f) else Color.Transparent)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(rowBounds.boundsInRoot())
                },
            )
            .padding(vertical = 6.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(50.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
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
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        if (trackNumber != null) {
            Spacer(Modifier.width(10.dp))
            Text(
                text = trackNumber.toString(),
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.width(20.dp),
            )
            Spacer(Modifier.width(10.dp))
        } else {
            Spacer(Modifier.width(12.dp))
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (item.isExplicit) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "E",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                }
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.isDownloaded) {
                    Icon(
                        imageVector = SonataIcons.Download,
                        contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.downloaded,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }

        dev.sonata.android.ui.TrackRowLikeButton(
            trackId = track.id,
            likedTint = MaterialTheme.colorScheme.primary,
            unlikedTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
            buttonSize = 34.dp,
            iconSize = 17.dp,
        )
        IconButton(
            onClick = { onOptionsClick(optionsBounds.boundsInRoot()) },
            modifier = Modifier
                .size(44.dp)
                .onGloballyPositioned { optionsBounds.coordinates = it },
        ) {
            Icon(
                imageVector = SonataIcons.MoreVert,
                contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.trackOptions,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReleaseHorizontalShelf(
    releases: List<ArtistReleaseItem>,
    onReleaseClick: (ArtistReleaseItem) -> Unit,
    onReleaseLongClick: (ArtistReleaseItem, Rect?) -> Unit = { _, _ -> },
) {
    val haptics = LocalHapticFeedback.current
    LazyRow(
        contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        itemsIndexed(
            items = releases,
            key = { index, item -> "release_${index}_${item.id}" },
            contentType = { _, _ -> "artist_release" },
        ) { _, release ->
            val coverReq = rememberArtworkRequest(
                url = release.thumbnailUrl.artworkAt(CARD_ART_PX),
                widthPx = 360,
                heightPx = 360,
            )
            val cardBounds = rememberLayoutBoundsHolder()
            Column(
                modifier = Modifier
                    .width(146.dp)
                    .onGloballyPositioned { cardBounds.coordinates = it }
                    .combinedClickable(
                        onClick = { onReleaseClick(release) },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onReleaseLongClick(release, cardBounds.boundsInRoot())
                        },
                    ),
            ) {
                Box(
                    modifier = Modifier
                        .size(146.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .border(
                            0.5.dp,
                            MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(12.dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (coverReq != null) {
                        AsyncImage(
                            model = coverReq,
                            contentDescription = release.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = SonataIcons.MusicNote,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }
                Spacer(Modifier.height(7.dp))
                Text(
                    text = release.title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = listOfNotNull(
                    release.year?.takeIf { it.isNotBlank() },
                    release.kindLabel.takeIf { it.isNotBlank() } ?: release.subtitle.takeIf { it.isNotBlank() },
                ).joinToString(" • ")
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SimilarArtistCard(
    artist: ArtistSimilarItem,
    onClick: () -> Unit,
) {
    val avatarReq = rememberArtworkRequest(
        url = artist.thumbnailUrl.artworkAt(CARD_ART_PX),
        widthPx = 280,
        heightPx = 280,
    )
    Column(
        modifier = Modifier
            .width(118.dp)
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(108.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (avatarReq != null) {
                AsyncImage(
                    model = avatarReq,
                    contentDescription = artist.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.Person,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(34.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = artist.name,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        artist.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun SectionHeaderRow(
    title: String,
    showChevron: Boolean = false,
    onHeaderClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onHeaderClick != null && showChevron) {
                    Modifier.clickable(onClick = onHeaderClick)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge.copy(
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            ),
            color = MaterialTheme.colorScheme.onBackground,
        )
        if (showChevron) {
            Icon(
                imageVector = SonataIcons.ChevronRight,
                contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.seeAll,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun FloatingTopCircleButton(
    onClick: () -> Unit,
    contentDescription: String,
    content: @Composable () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    Box(
        modifier = Modifier
            .size(44.dp)
            .sonataThemeGlassButton(
                shape = CircleShape,
                fallbackColor = tokens.eclipseSurface.copy(alpha = 0.88f),
                shadowElevation = 8.dp,
            )
            .clickable(onClick = onClick, onClickLabel = contentDescription),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun FloatingShareAndAvatarPill(
    userAvatarUrl: String?,
    onShareClick: () -> Unit,
    onAvatarClick: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val avatarReq = rememberArtworkRequest(
        url = userAvatarUrl.artworkAt(ROW_ART_PX),
        widthPx = ROW_ART_PX,
        heightPx = ROW_ART_PX,
    )

    Row(
        modifier = Modifier
            .height(44.dp)
            .sonataThemeGlassButton(
                shape = CircleShape,
                fallbackColor = tokens.eclipseSurface.copy(alpha = 0.88f),
                shadowElevation = 8.dp,
            )
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val pillStrings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .clickable(onClick = onShareClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = ArtistShareIcon,
                contentDescription = pillStrings.shareArtist,
                tint = tokens.onSurfacePrimary,
                modifier = Modifier.size(18.dp),
            )
        }

        Box(
            modifier = Modifier
                .width(1.dp)
                .height(18.dp)
                .background(tokens.onSurfacePrimary.copy(alpha = 0.22f)),
        )

        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(tokens.onSurfacePrimary.copy(alpha = 0.10f))
                .clickable(onClick = onAvatarClick),
            contentAlignment = Alignment.Center,
        ) {
            if (avatarReq != null) {
                AsyncImage(
                    model = avatarReq,
                    contentDescription = pillStrings.account,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.Person,
                    contentDescription = pillStrings.account,
                    tint = tokens.onSurfacePrimary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

private val ArtistPlusIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "ArtistPlus",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2.2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(12f, 5f)
            lineTo(12f, 19f)
            moveTo(5f, 12f)
            lineTo(19f, 12f)
        }
    }.build()
}

private val ArtistShareIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "ArtistShare",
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
            moveTo(12f, 3f)
            lineTo(12f, 14f)
            moveTo(7.5f, 7.5f)
            lineTo(12f, 3f)
            lineTo(16.5f, 7.5f)
            moveTo(5f, 13f)
            lineTo(5f, 19f)
            arcTo(2f, 2f, 0f, false, false, 7f, 21f)
            lineTo(17f, 21f)
            arcTo(2f, 2f, 0f, false, false, 19f, 19f)
            lineTo(19f, 13f)
        }
    }.build()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AboutArtistSection(
    artistName: String,
    bio: String?,
    subscriberText: String?,
    monthlyListeners: String?,
) {
    var expanded by remember(artistName, bio) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PAGE_GUTTER)
            .animateContentSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "${dev.sonata.android.ui.i18n.LocalSonataStrings.current.aboutArtist} $artistName",
            style = MaterialTheme.typography.titleLarge.copy(
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            ),
            color = MaterialTheme.colorScheme.onBackground,
        )

        if (!bio.isNullOrBlank()) {
            Text(
                text = bio.trim(),
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (bio.length > 140) {
                val aboutStrings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                Text(
                    text = if (expanded) aboutStrings.showLess else aboutStrings.showMore,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { expanded = !expanded }
                        .padding(vertical = 2.dp),
                )
            }
        }

        val pills = listOfNotNull(
            subscriberText?.takeIf { it.isNotBlank() }?.let { SonataIcons.Person to it },
            monthlyListeners?.takeIf { it.isNotBlank() }?.let { SonataIcons.GraphicEq to it },
        )
        if (pills.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                pills.forEach { (icon, label) ->
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ArtistLoadingSkeleton(
    artistName: String?,
    heroUrl: String?,
    statusTop: androidx.compose.ui.unit.Dp,
    moodyWash: Color,
    bottomPadding: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    val heroHeight = 360.dp + statusTop
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
    val columnCount = when {
        screenWidth >= 900.dp -> 3
        screenWidth >= 600.dp -> 2
        else -> 1
    }
    val heroReq = rememberArtworkRequest(
        url = heroUrl.artworkAt(HEADER_ART_PX),
        widthPx = HEADER_ART_PX,
        heightPx = HEADER_ART_PX,
    )

    SonataShimmerHost {
        LazyColumn(
            modifier = modifier,
            contentPadding = PaddingValues(bottom = bottomPadding),
            userScrollEnabled = false,
        ) {
            item(key = "artist_skel_hero") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(heroHeight),
                ) {
                    if (heroReq != null) {
                        AsyncImage(
                            model = heroReq,
                            contentDescription = artistName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        ShimmerBox(modifier = Modifier.fillMaxSize(), shape = RoundedCornerShape(0.dp))
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                dev.sonata.android.ui.smoothScrimBrush(
                                    from = Color.Black.copy(alpha = 0.34f),
                                    to = Color.Black.copy(alpha = 0f),
                                    endFraction = 0.35f,
                                ),
                            )
                            .background(
                                dev.sonata.android.ui.smoothScrimBrush(
                                    from = moodyWash.copy(alpha = 0f),
                                    to = moodyWash,
                                    startFraction = 0.35f,
                                ),
                            ),
                    )
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 14.dp),
                    ) {
                        if (!artistName.isNullOrBlank()) {
                            Text(
                                text = artistName,
                                style = MaterialTheme.typography.headlineLarge.copy(
                                    fontSize = 34.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                ),
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            ShimmerBox(Modifier.width(210.dp).height(34.dp), RoundedCornerShape(8.dp))
                        }
                        Spacer(Modifier.height(18.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ShimmerBox(Modifier.size(48.dp), CircleShape)
                            ShimmerBox(Modifier.weight(1f).height(48.dp), CircleShape)
                            ShimmerBox(Modifier.size(48.dp), CircleShape)
                        }
                    }
                }
            }

            item(key = "artist_skel_latest") {
                Spacer(Modifier.height(14.dp))
                Column(
                    modifier = Modifier.padding(horizontal = PAGE_GUTTER),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ShimmerBox(Modifier.width(130.dp).height(20.dp), RoundedCornerShape(6.dp))
                    ShimmerBox(Modifier.fillMaxWidth().height(88.dp), RoundedCornerShape(16.dp))
                }
            }

            item(key = "artist_skel_songs") {
                Spacer(Modifier.height(22.dp))
                Column(
                    modifier = Modifier.padding(horizontal = PAGE_GUTTER),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ShimmerBox(Modifier.width(110.dp).height(20.dp), RoundedCornerShape(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        repeat(columnCount) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                repeat(4) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        ShimmerBox(Modifier.size(50.dp), RoundedCornerShape(8.dp))
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            ShimmerBox(Modifier.fillMaxWidth(0.75f).height(14.dp), RoundedCornerShape(4.dp))
                                            ShimmerBox(Modifier.fillMaxWidth(0.45f).height(11.dp), RoundedCornerShape(4.dp))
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
