/*
 * Full-screen Followed Artists manager for Sonata Android.
 *
 * Adapts to Basic, Crimson Reliquary, and Material 3 Expressive themes in both
 * light and dark modes. Displays the active streaming service's followed artists
 * with artwork, metadata, tap-to-open artist detail, refresh support, clean empty
 * states, and a single Follow/Following toggle per artist row.
 */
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.viewmodel.canonicalArtistSubscriptionKey
import dev.sonata.android.viewmodel.displayName
import kotlinx.coroutines.delay
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidHomeCard

@Composable
fun FollowedArtistsScreen(
    artists: List<AndroidHomeCard>,
    subscribedArtistIds: Set<String>,
    signedIn: Boolean,
    activeProvider: AndroidCatalogProvider,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onSignIn: () -> Unit,
    onOpenArtist: (artistId: String, artistName: String) -> Unit,
    onToggleFollow: (AndroidHomeCard) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val statusTop = rememberSafeTopInset()
    val isCrimson = tokens.designTheme == DesignTheme.CRIMSON_RELIQUARY
    val isM3 = tokens.designTheme == DesignTheme.MATERIAL_3

    val pageBg = if (isM3) scheme.background else tokens.eclipseBase
    val cardBg = if (isM3) scheme.surfaceContainerLow else tokens.eclipseCard
    val controlBg = if (isM3) scheme.surfaceContainerHigh else tokens.eclipseCard
    val strokeColor = if (isM3) scheme.outlineVariant.copy(alpha = 0.55f) else tokens.cardStroke
    val primaryText = if (isM3) scheme.onSurface else tokens.onSurfacePrimary
    val secondaryText = if (isM3) scheme.onSurfaceVariant else tokens.onSurfaceSecondary
    val accent = if (isM3) scheme.primary else tokens.petalLavender
    val cardShape = remember(isM3, isCrimson) {
        when {
            isM3 -> RoundedCornerShape(22.dp)
            isCrimson -> RoundedCornerShape(16.dp)
            else -> RoundedCornerShape(18.dp)
        }
    }

    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(refreshing) {
        if (refreshing) {
            delay(750L)
            refreshing = false
        }
    }

    // Retain artists toggled during this screen session so an accidental unfollow flips cleanly
    // to "+ Follow" in place until the user refreshes or leaves the screen.
    var sessionTouchedArtists by remember(activeProvider) {
        mutableStateOf<Map<String, AndroidHomeCard>>(emptyMap())
    }
    var displayArtists by remember(activeProvider) { mutableStateOf(artists) }
    LaunchedEffect(artists, signedIn, sessionTouchedArtists) {
        if (!signedIn) {
            if (sessionTouchedArtists.isNotEmpty()) {
                sessionTouchedArtists = emptyMap()
            }
            displayArtists = emptyList()
            return@LaunchedEffect
        }
        val incomingByKey = LinkedHashMap<String, AndroidHomeCard>(artists.size)
        for (card in artists) {
            val k = canonicalArtistSubscriptionKey(card.id).ifBlank { card.id.trim() }.lowercase()
            if (k.isNotBlank()) {
                incomingByKey[k] = card
            }
        }
        val merged = ArrayList<AndroidHomeCard>(artists.size + sessionTouchedArtists.size)
        val addedKeys = HashSet<String>(artists.size + sessionTouchedArtists.size)
        for (existing in displayArtists) {
            val k = canonicalArtistSubscriptionKey(existing.id).ifBlank { existing.id.trim() }.lowercase()
            if (k.isBlank()) continue
            val fresh = incomingByKey[k]
            if (fresh != null && addedKeys.add(k)) {
                merged.add(fresh)
            } else if (k in sessionTouchedArtists && addedKeys.add(k)) {
                merged.add(sessionTouchedArtists.getValue(k))
            }
        }
        for (fresh in artists) {
            val k = canonicalArtistSubscriptionKey(fresh.id).ifBlank { fresh.id.trim() }.lowercase()
            if (k.isNotBlank() && addedKeys.add(k)) {
                merged.add(fresh)
            }
        }
        displayArtists = merged
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(pageBg)
            .padding(top = statusTop)
            .navigationBarsPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxSize(),
        ) {
            // Top bar with back, title, active provider badge, and refresh button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(controlBg)
                        .border(0.75.dp, strokeColor, CircleShape)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.ChevronLeft,
                        contentDescription = strings.back,
                        tint = primaryText,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.followedArtistsTitle,
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontWeight = FontWeight.Bold,
                            fontFamily = if (isCrimson) FontFamily.Serif else FontFamily.Default,
                        ),
                        color = primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = if (artists.isNotEmpty()) {
                        "${activeProvider.displayName()} · ${strings.followedArtistsCount(artists.size)}"
                    } else {
                        activeProvider.displayName()
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(controlBg)
                        .border(0.75.dp, strokeColor, CircleShape)
                        .clickable(enabled = !refreshing) {
                            sessionTouchedArtists = emptyMap()
                            refreshing = true
                            onRefresh()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (refreshing) {
                        CircularProgressIndicator(
                            color = accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp),
                        )
                    } else {
                        Icon(
                            imageVector = FollowedArtistsRefreshIcon,
                            contentDescription = strings.refresh,
                            tint = primaryText,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }

            if (displayArtists.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp, vertical = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(cardBg)
                            .border(0.75.dp, strokeColor, cardShape)
                            .padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(accent.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = SonataIcons.Person,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Text(
                            text = strings.followedArtistsEmptyTitle,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                fontFamily = if (isCrimson) FontFamily.Serif else FontFamily.Default,
                            ),
                            color = primaryText,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = if (signedIn) {
                                strings.followedArtistsEmptySubtitle
                            } else {
                                strings.followedArtistsSignInHint
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = secondaryText,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(4.dp))
                        val ctaFg = if (accent.luminance() > 0.5f) Color(0xFF111114) else Color.White
                        Row(
                            modifier = Modifier
                                .heightIn(min = 42.dp)
                                .clip(CircleShape)
                                .background(accent)
                                .clickable {
                                    if (signedIn) {
                                        sessionTouchedArtists = emptyMap()
                                        refreshing = true
                                        onRefresh()
                                    } else {
                                        onSignIn()
                                    }
                                }
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (signedIn) FollowedArtistsRefreshIcon else SonataIcons.Person,
                                contentDescription = null,
                                tint = ctaFg,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = if (signedIn) strings.refresh else strings.signIn,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = ctaFg,
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = PAGE_GUTTER,
                        end = PAGE_GUTTER,
                        top = 6.dp,
                        bottom = 28.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(
                        items = displayArtists,
                        key = { card -> card.id.ifBlank { card.title } },
                        contentType = { "followed_artist_row" },
                    ) { artist ->
                        val canonicalKey = canonicalArtistSubscriptionKey(artist.id)
                        val rawKey = artist.id.trim()
                        val isFollowed = canonicalKey.isNotBlank() && subscribedArtistIds.any { id ->
                            id.equals(canonicalKey, ignoreCase = true) || id.equals(rawKey, ignoreCase = true)
                        }
                        FollowedArtistRow(
                            artist = artist,
                            isFollowed = isFollowed,
                            cardBg = cardBg,
                            strokeColor = strokeColor,
                            primaryText = primaryText,
                            secondaryText = secondaryText,
                            accent = accent,
                            isCrimson = isCrimson,
                            isM3 = isM3,
                            cardShape = cardShape,
                            onClick = { onOpenArtist(artist.id, artist.title) },
                            onToggleFollow = {
                                val sessionKey = canonicalKey.ifBlank { rawKey }.lowercase()
                                if (sessionKey.isNotBlank()) {
                                    sessionTouchedArtists = sessionTouchedArtists + (sessionKey to artist)
                                }
                                onToggleFollow(artist)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FollowedArtistRow(
    artist: AndroidHomeCard,
    isFollowed: Boolean,
    cardBg: Color,
    strokeColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accent: Color,
    isCrimson: Boolean,
    isM3: Boolean,
    cardShape: RoundedCornerShape,
    onClick: () -> Unit,
    onToggleFollow: () -> Unit,
) {
    val strings = LocalSonataStrings.current
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val avatarReq = rememberArtworkRequest(
        url = artist.thumbnailUrl.artworkAt(ROW_ART_PX),
        widthPx = ROW_ART_PX,
        heightPx = ROW_ART_PX,
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(cardBg)
            .border(0.75.dp, strokeColor, cardShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(CircleShape)
                .background(primaryText.copy(alpha = 0.08f))
                .border(0.5.dp, strokeColor, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (avatarReq != null) {
                AsyncImage(
                    model = avatarReq,
                    contentDescription = artist.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.Person,
                    contentDescription = null,
                    tint = secondaryText,
                    modifier = Modifier.size(24.dp),
                )
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = artist.title,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = if (isCrimson) FontFamily.Serif else FontFamily.Default,
                ),
                color = primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val subText = artist.subtitle.takeIf { it.isNotBlank() } ?: strings.artistDefault
            Spacer(Modifier.height(2.dp))
            Text(
                text = subText,
                style = MaterialTheme.typography.bodySmall,
                color = secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val toggleCd = if (isFollowed) {
            strings.unfollowArtistCd(artist.title)
        } else {
            strings.followArtistCd(artist.title)
        }
        val toggleBg = when {
            isFollowed && isM3 -> scheme.primaryContainer
            isFollowed -> accent.copy(alpha = if (tokens.isDark) 0.18f else 0.14f)
            isM3 -> scheme.surfaceContainerHighest
            else -> primaryText.copy(alpha = 0.08f)
        }
        val toggleFg = when {
            isFollowed && isM3 -> scheme.onPrimaryContainer
            isFollowed -> accent
            else -> primaryText
        }
        val toggleBorder = if (isFollowed) accent.copy(alpha = 0.48f) else strokeColor

        Row(
            modifier = Modifier
                .heightIn(min = 38.dp)
                .clip(CircleShape)
                .background(toggleBg)
                .border(0.85.dp, toggleBorder, CircleShape)
                .semantics { contentDescription = toggleCd }
                .clickable(onClick = onToggleFollow)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = if (isFollowed) SonataIcons.Check else SonataIcons.Add,
                contentDescription = null,
                tint = toggleFg,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = if (isFollowed) strings.following else strings.follow,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = toggleFg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private val FollowedArtistsRefreshIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "FollowedArtistsRefresh",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2.0f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(20f, 12f)
            arcTo(8f, 8f, 0f, true, true, 17.66f, 6.34f)
            moveTo(20f, 4f)
            lineTo(20f, 9f)
            lineTo(15f, 9f)
        }
    }.build()
}
