package dev.sonata.android.ui.wear

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ButtonGroup
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.sonata.android.PinnedCollectionEntry
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalWearStrings
import dev.sonata.android.viewmodel.CollectionDetailUiState
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryUiState
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack

@Composable
internal fun WearPlaylistsScreen(
    libraryState: LibraryUiState,
    homeExploreState: HomeExploreUiState,
    downloadsCount: Int,
    onOpenDownloads: () -> Unit,
    onOpenRecentPlayed: () -> Unit,
    onOpenPlaylist: (AndroidPlaylist) -> Unit,
    onOpenPinnedCollection: (PinnedCollectionEntry) -> Unit,
    onOpenCard: (AndroidHomeCard, List<AndroidTrack>) -> Unit,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onRefreshLibrary: () -> Unit,
    onOpenSearch: () -> Unit,
) {
    val strings = LocalWearStrings.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    val allShelves = homeExploreState.radioMixShelves + homeExploreState.shelves + homeExploreState.exploreShelves
    val allCards = allShelves.flatMap { it.cards }.distinctBy { it.id }
    val playableCards = allCards
        .filter {
            it.kind == AndroidHomeCardKind.PLAYLIST ||
                it.kind == AndroidHomeCardKind.ALBUM ||
                it.kind == AndroidHomeCardKind.SONG ||
                it.kind == AndroidHomeCardKind.VIDEO
        }
        .take(16)
    val moodCards = allCards.filter { it.kind == AndroidHomeCardKind.MOOD }.take(8)
    val combinedCards = if (playableCards.isNotEmpty()) playableCards else moodCards
    val homeTracks = allShelves.flatMap { it.tracks }.distinctBy { it.id }.take(15)

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            EdgeButton(
                onClick = onOpenSearch,
                buttonSize = EdgeButtonSize.Small,
                modifier = Modifier.scrollable(
                    state = listState,
                    orientation = Orientation.Vertical,
                    reverseDirection = true,
                    overscrollEffect = rememberOverscrollEffect(),
                ),
            ) {
                Icon(
                    imageVector = SonataIcons.Search,
                    contentDescription = strings.searchSongsAction,
                    modifier = Modifier.size(ButtonDefaults.IconSize),
                )
            }
        },
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(listState),
        ) {
            item {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(text = strings.playlistsTitle)
                }
            }

            if (downloadsCount > 0 || libraryState.lastPlayedTracks.isNotEmpty()) {
                item {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text(text = strings.quickSourcesHeader)
                    }
                }
            }

            if (downloadsCount > 0) {
                item(key = "wear_downloads") {
                    WearActionRow(
                        title = strings.downloadsTitle,
                        subtitle = strings.songsCount(downloadsCount),
                        icon = SonataIcons.Download,
                        transformationSpec = transformationSpec,
                        onClick = onOpenDownloads,
                    )
                }
            }

            if (libraryState.lastPlayedTracks.isNotEmpty()) {
                item(key = "wear_recent") {
                    WearActionRow(
                        title = strings.recentPlayedTitle,
                        subtitle = strings.songsCount(libraryState.lastPlayedTracks.size),
                        icon = SonataIcons.History,
                        transformationSpec = transformationSpec,
                        onClick = onOpenRecentPlayed,
                    )
                }
            }

            if (libraryState.playlists.isNotEmpty()) {
                item {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text(text = strings.yourPlaylistsHeader)
                    }
                }
                items(
                    items = libraryState.playlists,
                    key = { pl -> "wear_pl_${pl.id}" },
                ) { playlist ->
                    WearActionRow(
                        title = playlist.name,
                        subtitle = null,
                        icon = SonataIcons.Queue,
                        imageUrl = playlist.thumbnailUrl,
                        transformationSpec = transformationSpec,
                        onClick = { onOpenPlaylist(playlist) },
                    )
                }
            }

            if (libraryState.pinnedCollections.isNotEmpty()) {
                items(
                    items = libraryState.pinnedCollections,
                    key = { entry -> "wear_pin_${entry.id}" },
                ) { entry ->
                    WearActionRow(
                        title = entry.title,
                        subtitle = entry.subtitle.takeIf { it.isNotBlank() },
                        icon = SonataIcons.PinFilled,
                        imageUrl = entry.coverUrl,
                        transformationSpec = transformationSpec,
                        onClick = { onOpenPinnedCollection(entry) },
                    )
                }
            }

            if (combinedCards.isNotEmpty() || homeTracks.isNotEmpty()) {
                item {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text(text = strings.mixesAndHomeHeader)
                    }
                }
                items(
                    items = combinedCards,
                    key = { card -> "wear_card_${card.id}" },
                ) { card ->
                    WearActionRow(
                        title = card.title,
                        subtitle = card.subtitle.takeIf { it.isNotBlank() },
                        icon = SonataIcons.MusicNote,
                        imageUrl = card.thumbnailUrl,
                        transformationSpec = transformationSpec,
                        onClick = { onOpenCard(card, homeTracks) },
                    )
                }
                items(
                    items = homeTracks,
                    key = { track -> "wear_home_trk_${track.id}" },
                ) { track ->
                    WearTrackRow(
                        track = track,
                        isActive = false,
                        transformationSpec = transformationSpec,
                        onClick = { onPlayTrack(track, homeTracks) },
                    )
                }
            }

            if (downloadsCount == 0 &&
                libraryState.lastPlayedTracks.isEmpty() &&
                libraryState.playlists.isEmpty() &&
                libraryState.pinnedCollections.isEmpty() &&
                combinedCards.isEmpty() &&
                homeTracks.isEmpty()
            ) {
                if (homeExploreState.loading) {
                    item(key = "wear_playlists_loading") {
                        Text(
                            text = strings.loadingText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    item(key = "wear_playlists_refresh") {
                        WearActionRow(
                            title = strings.refreshLibraryAction,
                            icon = SonataIcons.Wifi,
                            transformationSpec = transformationSpec,
                            onClick = onRefreshLibrary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun WearCollectionDetailScreen(
    title: String,
    tracks: List<AndroidTrack>,
    isLoading: Boolean,
    activeTrackId: String?,
    detailState: CollectionDetailUiState?,
    onPlayAll: () -> Unit,
    onShufflePlay: () -> Unit,
    onPlayTrack: (AndroidTrack) -> Unit,
) {
    val strings = LocalWearStrings.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val resolvedTitle = detailState?.collectionTitle ?: title
    val coverUrl = detailState?.collectionCoverUrl
        ?: tracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl

    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(listState),
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (!coverUrl.isNullOrBlank()) {
                        WearArtworkThumb(
                            imageUrl = coverUrl,
                            modifier = Modifier.size(44.dp),
                            cornerRadiusDp = 12,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                    Text(
                        text = resolvedTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                    if (tracks.isNotEmpty()) {
                        Text(
                            text = strings.songsCount(tracks.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }

            if (tracks.isNotEmpty()) {
                item(key = "wear_detail_actions") {
                    val playInteraction = remember { MutableInteractionSource() }
                    val shuffleInteraction = remember { MutableInteractionSource() }
                    ButtonGroup(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    ) {
                        Button(
                            onClick = onPlayAll,
                            modifier = Modifier.animateWidth(playInteraction),
                            interactionSource = playInteraction,
                            colors = ButtonDefaults.buttonColors(),
                            icon = {
                                Icon(
                                    imageVector = SonataIcons.Play,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = strings.playAllAction,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                        Button(
                            onClick = onShufflePlay,
                            modifier = Modifier.animateWidth(shuffleInteraction),
                            interactionSource = shuffleInteraction,
                            colors = ButtonDefaults.filledTonalButtonColors(),
                            icon = {
                                Icon(
                                    imageVector = SonataIcons.Shuffle,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = strings.shufflePlayAction,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
            }

            if (isLoading && tracks.isEmpty()) {
                item(key = "wear_detail_loading") {
                    Text(
                        text = strings.loadingText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else if (tracks.isEmpty()) {
                item(key = "wear_detail_empty") {
                    Text(
                        text = strings.emptyPlaylistText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                items(
                    items = tracks,
                    key = { track -> "wear_col_trk_${track.id}" },
                ) { track ->
                    WearTrackRow(
                        track = track,
                        isActive = track.id == activeTrackId,
                        transformationSpec = transformationSpec,
                        onClick = { onPlayTrack(track) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun WearMoodCategoryScreen(
    title: String,
    shelves: List<AndroidHomeShelf>,
    isLoading: Boolean,
    activeTrackId: String?,
    onOpenCard: (AndroidHomeCard, List<AndroidTrack>) -> Unit,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
) {
    val strings = LocalWearStrings.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val cards = shelves.flatMap { it.cards }
        .filter {
            it.kind == AndroidHomeCardKind.PLAYLIST ||
                it.kind == AndroidHomeCardKind.ALBUM ||
                it.kind == AndroidHomeCardKind.SONG ||
                it.kind == AndroidHomeCardKind.VIDEO
        }
        .distinctBy { it.id }
    val tracks = shelves.flatMap { it.tracks }.distinctBy { it.id }

    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(listState),
        ) {
            item {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(
                        text = title,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (isLoading && cards.isEmpty() && tracks.isEmpty()) {
                item(key = "wear_mood_loading") {
                    Text(
                        text = strings.loadingText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else if (cards.isEmpty() && tracks.isEmpty()) {
                item(key = "wear_mood_empty") {
                    Text(
                        text = strings.emptyPlaylistText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                items(
                    items = cards,
                    key = { card -> "wear_mood_card_${card.id}" },
                ) { card ->
                    WearActionRow(
                        title = card.title,
                        subtitle = card.subtitle.takeIf { it.isNotBlank() },
                        icon = SonataIcons.Queue,
                        imageUrl = card.thumbnailUrl,
                        transformationSpec = transformationSpec,
                        onClick = { onOpenCard(card, tracks) },
                    )
                }
                items(
                    items = tracks,
                    key = { track -> "wear_mood_trk_${track.id}" },
                ) { track ->
                    WearTrackRow(
                        track = track,
                        isActive = track.id == activeTrackId,
                        transformationSpec = transformationSpec,
                        onClick = { onPlayTrack(track, tracks) },
                    )
                }
            }
        }
    }
}
