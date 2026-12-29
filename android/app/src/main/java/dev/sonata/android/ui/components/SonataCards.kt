/*
 * Sonata-distinct editorial card components and asymmetric Split-Hero detail header.
 */
package dev.sonata.android.ui.components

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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.LocalAppBackdrop
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.sonataThemeGlassButton
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.HEADER_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.sonataGlassSurface
import uniffi.sonata_android.AndroidTrack

/**
 * Clean 148.dp square cover + title card for Home's "Last Played" horizontal strip.
 * Supports long-press to open [TrackOptionsMenu] with haptic feedback.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SonataLastPlayedSquareCard(
    title: String,
    artworkUrl: String?,
    isCurrent: Boolean = false,
    onClick: () -> Unit,
    onLongClick: ((Rect?) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val themeTokens = LocalLunariaColors.current
    val cardSize = 142.dp
    val cornerRadius = 14.dp
    val cardShape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val sizedUrl = remember(artworkUrl) { artworkUrl.artworkAt(CARD_ART_PX) }
    val request = rememberArtworkRequest(sizedUrl, 360, 360)
    val haptics = LocalHapticFeedback.current
    val cardBounds = rememberLayoutBoundsHolder()

    Column(
        modifier = modifier
            .width(cardSize)
            .onGloballyPositioned { cardBounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = if (onLongClick != null) {
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongClick(cardBounds.boundsInRoot())
                    }
                } else {
                    null
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .size(cardSize)
                .then(
                    if (isCurrent) {
                        Modifier.shadow(
                            elevation = 10.dp,
                            shape = cardShape,
                            spotColor = themeTokens.activeGlowColor,
                            ambientColor = themeTokens.activeGlowColor,
                        )
                    } else {
                        Modifier
                    },
                )
                .clip(cardShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    width = if (isCurrent) 1.25.dp else 0.5.dp,
                    color = if (isCurrent) themeTokens.petalLavender else themeTokens.cardStroke.copy(alpha = 0.55f),
                    shape = cardShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (request != null) {
                AsyncImage(
                    model = request,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(32.dp),
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.5.sp,
                lineHeight = 17.sp,
            ),
            color = if (isCurrent) themeTokens.petalLavender else MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * Clean square card for albums, mixes, and playlists (proportional 148.dp size, zero play-button overlay).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SonataEditorialCard(
    title: String,
    subtitle: String,
    artworkUrl: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") badgeLabel: String? = null,
    @Suppress("UNUSED_PARAMETER") onPlayClick: (() -> Unit)? = null,
    onLongClick: ((Rect?) -> Unit)? = null,
    width: Dp = 148.dp,
    isPinned: Boolean = false,
    isCurrent: Boolean = false,
) {
    val themeTokens = LocalLunariaColors.current
    val haptics = LocalHapticFeedback.current
    val cardShape = if (themeTokens.isBasic) RoundedCornerShape(14.dp) else themeTokens.cardShape
    val sizedUrl = remember(artworkUrl) { artworkUrl.artworkAt(CARD_ART_PX) }
    val request = rememberArtworkRequest(sizedUrl, 360, 360)
    val cardBounds = rememberLayoutBoundsHolder()

    Column(
        modifier = modifier
            .width(width)
            .onGloballyPositioned { cardBounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { callback ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        callback(cardBounds.boundsInRoot())
                    }
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .then(
                    if (isCurrent) {
                        Modifier.shadow(
                            elevation = 10.dp,
                            shape = cardShape,
                            spotColor = themeTokens.activeGlowColor,
                            ambientColor = themeTokens.activeGlowColor,
                        )
                    } else {
                        Modifier
                    },
                )
                .clip(cardShape)
                .then(
                    if (request == null) {
                        Modifier.background(MaterialTheme.colorScheme.surfaceVariant)
                    } else {
                        Modifier
                    },
                )
                .border(
                    width = if (isCurrent) 1.25.dp else 0.5.dp,
                    color = if (isCurrent) themeTokens.petalLavender else themeTokens.cardStroke.copy(alpha = 0.55f),
                    shape = cardShape,
                ),
        ) {
            if (request != null) {
                AsyncImage(
                    model = request,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(34.dp)
                        .align(Alignment.Center),
                )
            }
            if (isPinned) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(7.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(themeTokens.eclipseSurface.copy(alpha = 0.88f))
                        .border(0.5.dp, themeTokens.cardStroke.copy(alpha = 0.65f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.PinFilled,
                        contentDescription = null,
                        tint = if (themeTokens.isBasic) themeTokens.onSurfacePrimary else themeTokens.petalLavender,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(7.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.5.sp,
                lineHeight = 17.sp,
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * Circular artist portrait card with subtle radial halo ring and centered caption.
 */
@Composable
fun SonataArtistCircleCard(
    name: String,
    artworkUrl: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    diameter: Dp = 124.dp,
) {
    val themeTokens = LocalLunariaColors.current
    val sizedUrl = remember(artworkUrl) { artworkUrl.artworkAt(CARD_ART_PX) }
    val request = rememberArtworkRequest(sizedUrl, 320, 320)

    Column(
        modifier = modifier
            .width(diameter + 8.dp)
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(diameter)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        0f to themeTokens.petalLavender.copy(alpha = 0.16f),
                        1f to MaterialTheme.colorScheme.surfaceVariant,
                    ),
                )
                .border(
                    width = 1.5.dp,
                    brush = Brush.linearGradient(
                        0f to themeTokens.glassRimTopLeft.copy(alpha = 0.50f),
                        1f to themeTokens.petalLavender.copy(alpha = 0.24f),
                    ),
                    shape = CircleShape,
                )
                .padding(3.dp)
                .clip(CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (request != null) {
                AsyncImage(
                    model = request,
                    contentDescription = name,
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
            text = name,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
