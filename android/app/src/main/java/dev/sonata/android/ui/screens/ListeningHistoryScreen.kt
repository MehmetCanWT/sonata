/*
 * Editorial, theme-adaptive Listening History screen across Basic, Crimson Reliquary, and Material 3.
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
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.CompactTrackRow
import dev.sonata.android.TrackScrollActivity
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.contrastingForegroundFor
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.sonataThemeAccent
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.themes.crimson.CrimsonTrackRow
import dev.sonata.android.ui.themes.material3.M3ExpressiveTrackRow
import uniffi.sonata_android.AndroidTrack
import java.util.Locale

@Composable
internal fun ListeningHistoryScreen(
    tracks: List<AndroidTrack>,
    activeTrackId: String?,
    isPlaying: Boolean,
    contentPadding: PaddingValues,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onShuffleAll: (List<AndroidTrack>) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current
    val listState = rememberLazyListState()
    val layoutDirection = LocalLayoutDirection.current
    TrackScrollActivity(listState)

    var filterQuery by rememberSaveable { mutableStateOf("") }
    val normalizedQuery = remember(filterQuery) { filterQuery.trim().lowercase(Locale.getDefault()) }
    val displayedTracks = remember(tracks, normalizedQuery) {
        if (normalizedQuery.isEmpty()) {
            tracks
        } else {
            tracks.filter { tr ->
                tr.title.lowercase(Locale.getDefault()).contains(normalizedQuery) ||
                    tr.artist.lowercase(Locale.getDefault()).contains(normalizedQuery) ||
                    tr.album.lowercase(Locale.getDefault()).contains(normalizedQuery)
            }
        }
    }

    val collageUrls = remember(tracks) {
        tracks.mapNotNull { it.thumbnailUrl?.takeIf(String::isNotBlank) }.distinct().take(4)
    }
    val totalMinutes = remember(tracks) {
        tracks.sumOf { (it.durationSecs ?: 0u).toLong() } / 60L
    }
    val uniqueArtistCount = remember(tracks) {
        tracks.map { it.artist.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
            .size
    }

    val effectivePadding = PaddingValues(
        start = contentPadding.calculateStartPadding(layoutDirection),
        top = contentPadding.calculateTopPadding() + 4.dp,
        end = contentPadding.calculateEndPadding(layoutDirection),
        bottom = contentPadding.calculateBottomPadding() + 28.dp,
    )

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = effectivePadding,
    ) {
        item(key = "history_hero", contentType = "history_hero") {
            HistoryHeroSummaryCard(
                tracks = tracks,
                collageUrls = collageUrls,
                totalMinutes = totalMinutes,
                uniqueArtistCount = uniqueArtistCount,
                onPlayAll = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    tracks.firstOrNull()?.let { onPlayTrack(it, tracks) }
                },
                onShuffleAll = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onShuffleAll(tracks)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
            )
        }

        if (tracks.size > 4) {
            item(key = "history_filter", contentType = "history_filter") {
                HistoryFilterBar(
                    query = filterQuery,
                    onQueryChange = { filterQuery = it },
                    placeholder = strings.overhaulExtra.searchInPlaylist,
                    clearCd = strings.clear,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                )
            }
        }

        if (tracks.isEmpty()) {
            item(key = "history_empty", contentType = "history_empty") {
                val cardShape = RoundedCornerShape(tokens.cardCornerRadius)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 18.dp)
                        .clip(cardShape)
                        .background(
                            if (tokens.isMaterial3) scheme.surfaceContainerLow else tokens.eclipseSurface,
                        )
                        .border(0.75.dp, tokens.cardStroke.copy(alpha = 0.6f), cardShape)
                        .padding(horizontal = 24.dp, vertical = 36.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(62.dp)
                            .clip(CircleShape)
                            .background(sonataThemeAccent().copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.History,
                            contentDescription = null,
                            tint = sonataThemeAccent(),
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    Text(
                        text = strings.listeningHistory,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Bold,
                            fontFamily = if (tokens.isCrimsonReliquary) FontFamily.Serif else FontFamily.Default,
                        ),
                        color = tokens.onSurfacePrimary,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = strings.playSongsToBuildHistory,
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.onSurfaceSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else if (displayedTracks.isEmpty()) {
            item(key = "history_filter_empty", contentType = "history_empty") {
                Text(
                    text = strings.noSearchResults,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onSurfaceSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 36.dp),
                )
            }
        } else {
            item(key = "history_list_spacer") {
                Spacer(Modifier.height(6.dp))
            }
            itemsIndexed(
                items = displayedTracks,
                key = { idx, tr -> "history_${idx}_${tr.id}" },
                contentType = { _, _ -> "history_track" },
            ) { idx, track ->
                val isCurrent = activeTrackId != null && track.id == activeTrackId
                when (tokens.designTheme) {
                    DesignTheme.MATERIAL_3 -> M3ExpressiveTrackRow(
                        track = track,
                        isCurrent = isCurrent,
                        isPlaying = isCurrent && isPlaying,
                        indexBadge = idx + 1,
                        onClick = { onPlayTrack(track, tracks) },
                        onOptions = { bounds -> onTrackOptions(track, bounds) },
                        onLongClick = { bounds -> onTrackLongClick(track, idx + 1, bounds) },
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                    DesignTheme.CRIMSON_RELIQUARY -> CrimsonTrackRow(
                        track = track,
                        isCurrent = isCurrent,
                        isPlaying = isCurrent && isPlaying,
                        indexBadge = idx + 1,
                        showDivider = idx < displayedTracks.lastIndex,
                        onClick = { onPlayTrack(track, tracks) },
                        onOptions = { bounds -> onTrackOptions(track, bounds) },
                        onLongClick = { bounds -> onTrackLongClick(track, idx + 1, bounds) },
                    )
                    DesignTheme.BASIC -> Column(
                        modifier = Modifier.padding(horizontal = PAGE_GUTTER),
                    ) {
                        CompactTrackRow(
                            track = track,
                            isCurrent = isCurrent,
                            isPlaying = isCurrent && isPlaying,
                            leadingIndex = idx + 1,
                            onClick = { onPlayTrack(track, tracks) },
                            onOptionsClick = { bounds -> onTrackOptions(track, bounds) },
                            onLongClick = { bounds -> onTrackLongClick(track, idx + 1, bounds) },
                        )
                        if (tokens.showTrackDividers && idx < displayedTracks.lastIndex) {
                            HorizontalDivider(
                                color = tokens.cardStroke.copy(alpha = 0.45f),
                                thickness = 0.5.dp,
                                modifier = Modifier.padding(start = 74.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryHeroSummaryCard(
    tracks: List<AndroidTrack>,
    collageUrls: List<String>,
    totalMinutes: Long,
    uniqueArtistCount: Int,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val accent = sonataThemeAccent()

    val cardShape = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(24.dp)
        DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(18.dp)
        DesignTheme.BASIC -> RoundedCornerShape(18.dp)
    }
    val cardBrush = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> Brush.verticalGradient(
            listOf(scheme.surfaceContainerHigh.copy(alpha = 0.72f), scheme.surfaceContainerLow),
        )
        DesignTheme.CRIMSON_RELIQUARY -> Brush.verticalGradient(
            listOf(tokens.eclipseCard, tokens.eclipseSurface),
        )
        DesignTheme.BASIC -> Brush.verticalGradient(
            listOf(tokens.eclipseSurface, tokens.eclipseCard.copy(alpha = 0.85f)),
        )
    }
    val borderColor = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.outlineVariant.copy(alpha = 0.36f)
        DesignTheme.CRIMSON_RELIQUARY -> tokens.petalLavender.copy(alpha = 0.28f)
        DesignTheme.BASIC -> tokens.cardStroke
    }

    val primaryFill = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.primary
        DesignTheme.CRIMSON_RELIQUARY -> tokens.petalLavender
        DesignTheme.BASIC -> tokens.onSurfacePrimary
    }
    val primaryFg = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.onPrimary
        else -> contrastingForegroundFor(primaryFill)
    }
    val secondaryFill = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> scheme.surfaceContainerHighest
        DesignTheme.CRIMSON_RELIQUARY -> tokens.eclipseSurface
        DesignTheme.BASIC -> if (tokens.isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.06f)
    }

    val summaryTitle = if (totalMinutes > 0L) {
        strings.tracksCountWithDuration(tracks.size, totalMinutes)
    } else {
        strings.tracksCount(tracks.size)
    }
    val metaLine = buildList {
        if (uniqueArtistCount > 0) add(strings.followedArtistsCount(uniqueArtistCount))
        tracks.firstOrNull()?.title?.takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString(" · ")

    Column(
        modifier = modifier
            .clip(cardShape)
            .background(cardBrush)
            .border(0.75.dp, borderColor, cardShape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            HistoryCollageArtwork(
                urls = collageUrls,
                accent = accent,
                modifier = Modifier.size(74.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = strings.recentlyPlayedFallback.uppercase(LocalConfiguration.current.locales.get(0) ?: Locale.ROOT),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                    ),
                    color = accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = summaryTitle,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.Bold,
                        fontFamily = if (tokens.isCrimsonReliquary) FontFamily.Serif else FontFamily.Default,
                    ),
                    color = tokens.onSurfacePrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (metaLine.isNotBlank()) {
                    Text(
                        text = metaLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.onSurfaceSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (tracks.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(CircleShape)
                        .background(primaryFill)
                        .clickable(onClick = onPlayAll)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.Play,
                        contentDescription = null,
                        tint = primaryFg,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = strings.playAll,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = primaryFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(CircleShape)
                        .background(secondaryFill)
                        .border(0.75.dp, tokens.cardStroke.copy(alpha = 0.65f), CircleShape)
                        .clickable(onClick = onShuffleAll)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.Shuffle,
                        contentDescription = null,
                        tint = tokens.onSurfacePrimary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = strings.shuffle,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.onSurfacePrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryCollageArtwork(
    urls: List<String>,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(tokens.eclipseCard)
            .border(0.75.dp, tokens.cardStroke.copy(alpha = 0.55f), shape),
        contentAlignment = Alignment.Center,
    ) {
        when {
            urls.size >= 4 -> {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        CollageTile(urls[0], Modifier.weight(1f).aspectRatio(1f))
                        CollageTile(urls[1], Modifier.weight(1f).aspectRatio(1f))
                    }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        CollageTile(urls[2], Modifier.weight(1f).aspectRatio(1f))
                        CollageTile(urls[3], Modifier.weight(1f).aspectRatio(1f))
                    }
                }
            }
            urls.isNotEmpty() -> {
                CollageTile(urls.first(), Modifier.fillMaxSize())
            }
            else -> {
                Icon(
                    imageVector = SonataIcons.History,
                    contentDescription = null,
                    tint = accent.copy(alpha = 0.78f),
                    modifier = Modifier.size(30.dp),
                )
            }
        }
    }
}

@Composable
private fun CollageTile(
    url: String,
    modifier: Modifier = Modifier,
) {
    val req = rememberArtworkRequest(url.artworkAt(CARD_ART_PX), CARD_ART_PX, CARD_ART_PX)
    if (req != null) {
        AsyncImage(
            model = req,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(modifier = modifier.background(LocalLunariaColors.current.eclipseSurface))
    }
}

@Composable
private fun HistoryFilterBar(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    clearCd: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val fieldShape = RoundedCornerShape(14.dp)
    val bg = if (tokens.isMaterial3) scheme.surfaceContainerHigh else tokens.eclipseSurface
    Row(
        modifier = modifier
            .height(42.dp)
            .clip(fieldShape)
            .background(bg)
            .border(0.75.dp, tokens.cardStroke.copy(alpha = 0.55f), fieldShape)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = SonataIcons.Search,
            contentDescription = null,
            tint = tokens.onSurfaceSecondary,
            modifier = Modifier.size(17.dp),
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onSurfaceSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = tokens.onSurfacePrimary),
                cursorBrush = SolidColor(sonataThemeAccent()),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .clickable { onQueryChange("") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.Close,
                    contentDescription = clearCd,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}
