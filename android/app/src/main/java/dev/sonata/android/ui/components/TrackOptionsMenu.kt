/*
 * Clean-room Liquid Glass floating 3-dot track options menu for Sonata Android.
 *
 * Designed without a black dimming overlay so the underlying artwork, shelves,
 * or song rows refract cleanly through the menu card via [Modifier.liquidGlass],
 * with theme-tailored geometry and contrast across Basic, Crimson Reliquary,
 * and Material 3 Expressive in both light and dark modes.
 */
package dev.sonata.android.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.LocalAppBackdrop
import dev.sonata.android.LocalLiquidGlassEnabled
import dev.sonata.android.LocalReduceDynamicBlur
import dev.sonata.android.backdrop.Backdrop
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.glassMenuDividerColor
import dev.sonata.android.glassMenuPrimaryInk
import dev.sonata.android.glassMenuSecondaryInk
import dev.sonata.android.glassMenuSurfaceTint
import dev.sonata.android.isGlassDarkSurface
import dev.sonata.android.isGlassSupported
import dev.sonata.android.liquidGlass
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.SonataRadioWavesIcon
import dev.sonata.android.ui.theme.sonataSpecularRim
import uniffi.sonata_android.AndroidTrack
import kotlin.math.roundToInt

internal val TrackMenuDivider: Color
    @Composable get() {
        val tokens = LocalLunariaColors.current
        val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
        if (glassOn || isGlassDarkSurface() != tokens.isDark) {
            return glassMenuDividerColor()
        }
        return when (tokens.designTheme) {
            DesignTheme.MATERIAL_3 -> MaterialTheme.colorScheme.outlineVariant.copy(
                alpha = if (tokens.isDark) 0.45f else 0.55f,
            )
            DesignTheme.CRIMSON_RELIQUARY -> tokens.cardStroke.copy(
                alpha = if (tokens.isDark) 0.72f else 0.80f,
            )
            DesignTheme.BASIC -> tokens.cardStroke.copy(
                alpha = if (tokens.isDark) 0.65f else 0.85f,
            )
        }
    }

internal fun menuCardShape(designTheme: DesignTheme): RoundedCornerShape = when (designTheme) {
    DesignTheme.BASIC -> RoundedCornerShape(24.dp)
    DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(20.dp)
    DesignTheme.MATERIAL_3 -> RoundedCornerShape(28.dp)
}

internal fun menuPreviewShape(designTheme: DesignTheme): RoundedCornerShape = when (designTheme) {
    DesignTheme.BASIC -> RoundedCornerShape(20.dp)
    DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(16.dp)
    DesignTheme.MATERIAL_3 -> RoundedCornerShape(24.dp)
}

internal fun menuQuickTileShape(designTheme: DesignTheme): RoundedCornerShape = when (designTheme) {
    DesignTheme.BASIC -> RoundedCornerShape(14.dp)
    DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(12.dp)
    DesignTheme.MATERIAL_3 -> RoundedCornerShape(16.dp)
}

internal fun menuRowShape(designTheme: DesignTheme): RoundedCornerShape = when (designTheme) {
    DesignTheme.BASIC -> RoundedCornerShape(12.dp)
    DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(10.dp)
    DesignTheme.MATERIAL_3 -> RoundedCornerShape(14.dp)
}

@Composable
internal fun Modifier.sonataMenuSurface(
    shape: RoundedCornerShape,
    elevation: Dp = 24.dp,
): Modifier {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
    val withShadow = this.shadow(
        elevation = elevation,
        shape = shape,
        clip = false,
        ambientColor = tokens.glassShadowColor,
        spotColor = tokens.glassShadowColor,
    )
    if (glassOn) {
        return withShadow
            .liquidGlass(shape = shape, surfaceTint = glassMenuSurfaceTint())
            .sonataSpecularRim(
                shape = shape,
                strokeWidth = 0.8.dp,
                accentGlow = tokens.isCrimsonReliquary && isGlassDarkSurface(),
            )
    }
    val darkSurface = isGlassDarkSurface()
    val surfaceBg = when {
        darkSurface && !tokens.isDark -> Color(0xFF141418).copy(alpha = 0.96f)
        !darkSurface && tokens.isDark -> Color(0xFFF6F2F8).copy(alpha = 0.97f)
        tokens.designTheme == DesignTheme.MATERIAL_3 -> scheme.surfaceContainerHigh.copy(alpha = 0.97f)
        tokens.designTheme == DesignTheme.CRIMSON_RELIQUARY -> tokens.eclipseSurface.copy(alpha = if (tokens.isDark) 0.96f else 0.97f)
        else -> tokens.eclipseSurface.copy(alpha = if (tokens.isDark) 0.95f else 0.98f)
    }
    val borderColor = when {
        darkSurface && !tokens.isDark -> Color.White.copy(alpha = 0.16f)
        !darkSurface && tokens.isDark -> Color.Black.copy(alpha = 0.12f)
        tokens.designTheme == DesignTheme.MATERIAL_3 -> scheme.outlineVariant.copy(alpha = if (tokens.isDark) 0.50f else 0.65f)
        tokens.designTheme == DesignTheme.CRIMSON_RELIQUARY -> tokens.petalLavender.copy(alpha = if (tokens.isDark) 0.34f else 0.24f)
        else -> tokens.cardStroke.copy(alpha = if (tokens.isDark) 0.90f else 1f)
    }
    return withShadow
        .clip(shape)
        .background(surfaceBg, shape)
        .border(0.85.dp, borderColor, shape)
}

@Composable
internal fun TrackMenuSectionDivider(
    modifier: Modifier = Modifier,
    horizontalInset: Dp = 14.dp,
) {
    HorizontalDivider(
        color = TrackMenuDivider,
        thickness = 0.5.dp,
        modifier = modifier.padding(horizontal = horizontalInset, vertical = 4.dp),
    )
}

/**
 * Compact Liquid Glass floating context menu for any track row (3-dot menu).
 * Renders with ZERO dark scrim so the scrollable page remains vibrant and refracts
 * naturally behind the menu surface.
 */
@Composable
fun TrackOptionsMenu(
    track: AndroidTrack?,
    isLiked: Boolean = false,
    @Suppress("UNUSED_PARAMETER") isDisliked: Boolean = false,
    isDownloaded: Boolean = false,
    activeDownload: ActiveDownload? = null,
    backdrop: Backdrop? = null,
    anchorBounds: Rect? = null,
    alignment: Alignment = Alignment.CenterEnd,
    onDismiss: () -> Unit,
    onToggleLike: (AndroidTrack) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onToggleDislike: (AndroidTrack) -> Unit = {},
    onShareInApp: (AndroidTrack) -> Unit = {},
    onAddToPlaylist: (AndroidTrack) -> Unit = {},
    onRemoveFromPlaylist: ((AndroidTrack) -> Unit)? = null,
    onStartRadio: (AndroidTrack) -> Unit = {},
    onPlayNext: (AndroidTrack) -> Unit = {},
    onAddToQueue: (AndroidTrack) -> Unit = {},
    onDownloadTrack: (AndroidTrack) -> Unit = {},
    onRemoveFromCache: (AndroidTrack) -> Unit = {},
    onOpenAlbum: (AndroidTrack) -> Unit = {},
    onOpenArtist: (AndroidTrack) -> Unit = {},
    onSongInfo: (AndroidTrack) -> Unit = {},
    onEditMetadata: ((AndroidTrack) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (track != null) {
        BackHandler(onBack = onDismiss)
    }

    AnimatedVisibility(
        visible = track != null,
        enter = fadeIn() + scaleIn(
            initialScale = 0.93f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMediumLow,
            ),
            transformOrigin = if (anchorBounds != null) TransformOrigin(0.85f, 0.20f) else TransformOrigin(0.85f, 0.5f),
        ),
        exit = fadeOut() + scaleOut(
            targetScale = 0.93f,
            transformOrigin = if (anchorBounds != null) TransformOrigin(0.85f, 0.20f) else TransformOrigin(0.85f, 0.5f),
        ),
        modifier = modifier.fillMaxSize(),
    ) {
        val currentTrack = track ?: return@AnimatedVisibility
        val targetBackdrop = backdrop ?: LocalAppBackdrop.current
        val outsideInteraction = remember { MutableInteractionSource() }
        val density = LocalDensity.current
        val menuWidth = 264.dp
        var containerOrigin by remember { mutableStateOf(Offset.Zero) }
        var menuHeightPx by remember(currentTrack.id) {
            mutableIntStateOf(with(density) { 460.dp.roundToPx() })
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Transparent)
                .onGloballyPositioned { containerOrigin = it.positionInRoot() }
                .clickable(
                    interactionSource = outsideInteraction,
                    indication = null,
                    onClick = onDismiss,
                )
                .then(
                    if (anchorBounds == null) {
                        Modifier
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 20.dp)
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = if (anchorBounds == null) alignment else Alignment.TopStart,
        ) {
            val anchoredOffsetModifier = if (anchorBounds != null) {
                val maxWidthPx = constraints.maxWidth
                val maxHeightPx = constraints.maxHeight
                val menuWidthPx = with(density) { menuWidth.roundToPx() }
                val edgePadPx = with(density) { 14.dp.roundToPx() }
                val topInsetPx = WindowInsets.statusBars.getTop(density) + edgePadPx
                val bottomInsetPx = WindowInsets.navigationBars.getBottom(density) + with(density) { 16.dp.roundToPx() }

                val rel = anchorBounds.translate(-containerOrigin.x, -containerOrigin.y)
                val isIconAnchor = rel.width < with(density) { 96.dp.toPx() }
                val rawX = if (isIconAnchor) {
                    (rel.right - menuWidthPx).roundToInt()
                } else {
                    (rel.center.x - menuWidthPx * 0.5f).roundToInt()
                }
                val maxX = (maxWidthPx - menuWidthPx - edgePadPx).coerceAtLeast(edgePadPx)
                val xPx = rawX.coerceIn(edgePadPx, maxX)

                val rawY = rel.top.roundToInt()
                val maxY = (maxHeightPx - menuHeightPx - bottomInsetPx).coerceAtLeast(topInsetPx)
                val yPx = rawY.coerceIn(topInsetPx, maxY)
                Modifier.offset { IntOffset(xPx, yPx) }
            } else {
                Modifier
            }

            CompositionLocalProvider(LocalAppBackdrop provides targetBackdrop) {
                val themeTokens = LocalLunariaColors.current
                val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                val menuShape = remember(themeTokens.designTheme) {
                    menuCardShape(themeTokens.designTheme)
                }
                val cardInteraction = remember { MutableInteractionSource() }
                Column(
                    modifier = anchoredOffsetModifier
                        .width(menuWidth)
                        .onSizeChanged { menuHeightPx = it.height }
                        .sonataMenuSurface(shape = menuShape, elevation = 24.dp)
                        .clickable(
                            interactionSource = cardInteraction,
                            indication = null,
                            onClick = {},
                        )
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 8.dp),
                ) {
                    // Compact track identity header
                    val thumbUrl = remember(currentTrack.id, currentTrack.thumbnailUrl) {
                        currentTrack.effectiveArtworkAt(ROW_ART_PX)
                    }
                    val thumbRequest = rememberArtworkRequest(thumbUrl, ROW_ART_PX, ROW_ART_PX)
                    val artShape = remember(themeTokens.designTheme) {
                        RoundedCornerShape(if (themeTokens.isMaterial3) 10.dp else 8.dp)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(artShape)
                                .background(themeTokens.eclipseCard)
                                .border(0.5.dp, themeTokens.cardStroke, artShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (thumbRequest != null) {
                                AsyncImage(
                                    model = thumbRequest,
                                    contentDescription = currentTrack.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Icon(
                                    imageVector = SonataIcons.MusicNote,
                                    contentDescription = null,
                                    tint = themeTokens.onSurfaceSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = currentTrack.title,
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = themeTokens.onSurfacePrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subtitleText = currentTrack.artist.ifBlank { currentTrack.album.orEmpty() }
                            if (subtitleText.isNotBlank()) {
                                Text(
                                    text = subtitleText,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                                    color = themeTokens.onSurfaceSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    TrackMenuSectionDivider(horizontalInset = 12.dp)

                    // Top quick actions: Like & Share
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val likeTint = when {
                            !isLiked -> themeTokens.onSurfacePrimary
                            themeTokens.isMaterial3 -> MaterialTheme.colorScheme.onSecondaryContainer
                            else -> themeTokens.petalLavender
                        }
                        TrackQuickTile(
                            icon = if (isLiked) SonataIcons.StarFilled else SonataIcons.Star,
                            label = if (isLiked) strings.saved else strings.like,
                            tint = likeTint,
                            active = isLiked,
                            onClick = {
                                onToggleLike(currentTrack)
                                onDismiss()
                            },
                            modifier = Modifier.weight(1f),
                        )
                        TrackQuickTile(
                            icon = TrackShareIcon,
                            label = strings.share,
                            tint = themeTokens.onSurfacePrimary,
                            onClick = {
                                onDismiss()
                                onShareInApp(currentTrack)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }

                    TrackMenuSectionDivider()

                    TrackMenuRow(
                        icon = TrackPlaylistAddIcon,
                        title = strings.addToPlaylist,
                        onClick = {
                            onDismiss()
                            onAddToPlaylist(currentTrack)
                        },
                    )
                    if (onRemoveFromPlaylist != null) {
                        TrackMenuRow(
                            icon = TrackTrashIcon,
                            title = strings.removeFromPlaylist,
                            isDestructive = true,
                            onClick = {
                                onRemoveFromPlaylist(currentTrack)
                                onDismiss()
                            },
                        )
                    }

                    TrackMenuSectionDivider()

                    TrackMenuRow(
                        icon = SonataRadioWavesIcon,
                        title = strings.startRadio,
                        onClick = {
                            onDismiss()
                            onStartRadio(currentTrack)
                        },
                    )
                    TrackMenuRow(
                        icon = TrackPlayNextIcon,
                        title = strings.playNext,
                        onClick = {
                            onDismiss()
                            onPlayNext(currentTrack)
                        },
                    )
                    TrackMenuRow(
                        icon = SonataIcons.Queue,
                        title = strings.addToQueue,
                        onClick = {
                            onDismiss()
                            onAddToQueue(currentTrack)
                        },
                    )

                    when {
                        activeDownload != null -> {
                            TrackMenuRow(
                                icon = SonataIcons.Download,
                                title = "${(activeDownload.progress * 100f).roundToInt()}%",
                                tint = themeTokens.petalLavender,
                                onClick = {
                                    onDismiss()
                                },
                            )
                        }
                        isDownloaded -> {
                            TrackMenuRow(
                                icon = TrackTrashIcon,
                                title = strings.removeDownload,
                                isDestructive = true,
                                onClick = {
                                    onRemoveFromCache(currentTrack)
                                    onDismiss()
                                },
                            )
                        }
                        else -> {
                            TrackMenuRow(
                                icon = SonataIcons.Download,
                                title = strings.download,
                                onClick = {
                                    onDownloadTrack(currentTrack)
                                    onDismiss()
                                },
                            )
                        }
                    }

                    TrackMenuSectionDivider()

                    TrackMenuRow(
                        icon = SonataIcons.MusicNote,
                        title = strings.openAlbum,
                        subtitle = currentTrack.album.takeIf { it.isNotBlank() } ?: currentTrack.title,
                        onClick = {
                            onDismiss()
                            onOpenAlbum(currentTrack)
                        },
                    )
                    if (currentTrack.artist.isNotBlank()) {
                        TrackMenuRow(
                            icon = SonataIcons.Person,
                            title = strings.goToArtist,
                            subtitle = currentTrack.artist,
                            onClick = {
                                onDismiss()
                                onOpenArtist(currentTrack)
                            },
                        )
                    }

                    TrackMenuSectionDivider()

                    TrackMenuRow(
                        icon = TrackInfoIcon,
                        title = strings.songInfo,
                        onClick = {
                            onDismiss()
                            onSongInfo(currentTrack)
                        },
                    )
                    if (onEditMetadata != null && currentTrack.id.startsWith("local:")) {
                        TrackMenuRow(
                            icon = TrackInfoIcon,
                            title = strings.editLocalMetadata,
                            onClick = {
                                onDismiss()
                                onEditMetadata(currentTrack)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun TrackQuickTile(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    backgroundColor: Color = Color.Transparent,
    verticalPadding: Dp = 10.dp,
    horizontalPadding: Dp = 8.dp,
) {
    val themeTokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "quickTileScale",
    )
    val tileShape = remember(themeTokens.designTheme) {
        menuQuickTileShape(themeTokens.designTheme)
    }
    val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
    val darkGlass = isGlassDarkSurface()
    val useGlassStyling = glassOn || darkGlass != themeTokens.isDark
    val primaryInk = if (useGlassStyling) glassMenuPrimaryInk() else themeTokens.onSurfacePrimary
    val resolvedBg = when {
        active -> when {
            themeTokens.isMaterial3 && !useGlassStyling -> scheme.secondaryContainer
            themeTokens.isCrimsonReliquary -> themeTokens.petalLavender.copy(alpha = if (darkGlass) 0.26f else 0.16f)
            useGlassStyling -> if (darkGlass) Color.White.copy(alpha = 0.20f) else Color.Black.copy(alpha = 0.10f)
            else -> themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.14f else 0.10f)
        }
        backgroundColor != Color.Transparent -> backgroundColor
        useGlassStyling -> if (darkGlass) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.055f)
        themeTokens.isMaterial3 -> scheme.surfaceContainerHighest.copy(alpha = if (themeTokens.isDark) 0.56f else 0.72f)
        else -> themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.06f else 0.045f)
    }
    val resolvedBorder = when {
        active -> when {
            themeTokens.isMaterial3 && !useGlassStyling -> scheme.primary.copy(alpha = 0.28f)
            themeTokens.isCrimsonReliquary -> themeTokens.petalLavender.copy(alpha = 0.52f)
            useGlassStyling -> if (darkGlass) Color.White.copy(alpha = 0.32f) else Color.Black.copy(alpha = 0.20f)
            else -> themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.26f else 0.20f)
        }
        useGlassStyling -> if (darkGlass) Color.White.copy(alpha = 0.18f) else Color.Black.copy(alpha = 0.12f)
        themeTokens.isMaterial3 -> scheme.outlineVariant.copy(alpha = 0.28f)
        else -> themeTokens.cardStroke.copy(alpha = if (themeTokens.isDark) 0.48f else 0.70f)
    }
    val labelColor = when {
        active && themeTokens.isMaterial3 && !useGlassStyling -> scheme.onSecondaryContainer
        else -> primaryInk
    }
    val iconTint = if (tint == themeTokens.onSurfacePrimary) primaryInk else tint
    Column(
        modifier = modifier
            .heightIn(min = 58.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(tileShape)
            .background(resolvedBg, tileShape)
            .border(0.75.dp, resolvedBorder, tileShape)
            .clickable(
                interactionSource = interactionSource,
                indication = androidx.compose.material3.ripple(),
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
            )
            .padding(vertical = verticalPadding, horizontal = horizontalPadding),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = iconTint,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.5.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = labelColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun TrackMenuRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    tint: Color = LocalLunariaColors.current.onSurfacePrimary,
    isDestructive: Boolean = false,
    onClick: () -> Unit,
    cornerRadius: Dp = 0.dp,
    horizontalPadding: Dp = 12.dp,
    verticalPadding: Dp = 10.dp,
) {
    val themeTokens = LocalLunariaColors.current
    val haptics = LocalHapticFeedback.current
    val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
    val darkGlass = isGlassDarkSurface()
    val useGlassStyling = glassOn || darkGlass != themeTokens.isDark
    val primaryInk = if (useGlassStyling) glassMenuPrimaryInk() else themeTokens.onSurfacePrimary
    val secondaryInk = if (useGlassStyling) glassMenuSecondaryInk() else themeTokens.onSurfaceSecondary
    val destructiveColor = if (useGlassStyling) {
        if (darkGlass) Color(0xFFFF6B6B) else Color(0xFFC62828)
    } else {
        themeTokens.destructive
    }
    val effectiveDestructive = isDestructive || tint == themeTokens.destructive
    val iconTint = when {
        effectiveDestructive -> destructiveColor
        tint == themeTokens.onSurfacePrimary -> primaryInk
        else -> tint
    }
    val titleColor = if (effectiveDestructive) destructiveColor else primaryInk
    val rowShape = remember(cornerRadius, themeTokens.designTheme) {
        if (cornerRadius > 0.dp) RoundedCornerShape(cornerRadius) else menuRowShape(themeTokens.designTheme)
    }
    val outerHorizontalMargin = if (cornerRadius > 0.dp) 0.dp else 6.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = outerHorizontalMargin)
            .heightIn(min = 48.dp)
            .clip(rowShape)
            .clickable {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(22.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(19.5.dp),
            )
        }
        Spacer(Modifier.width(13.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                    color = if (effectiveDestructive) {
                        destructiveColor.copy(alpha = 0.84f)
                    } else {
                        secondaryInk
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal val TrackPlaylistAddIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "TrackPlaylistAdd",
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
            moveTo(4f, 6f)
            lineTo(16f, 6f)
            moveTo(4f, 11f)
            lineTo(16f, 11f)
            moveTo(4f, 16f)
            lineTo(11f, 16f)
            moveTo(18f, 13f)
            lineTo(18f, 20f)
            moveTo(14.5f, 16.5f)
            lineTo(21.5f, 16.5f)
        }
    }.build()
}

internal val TrackPlayNextIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "TrackPlayNext",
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
            moveTo(4f, 7f)
            lineTo(19f, 7f)
            moveTo(4f, 12f)
            lineTo(14f, 12f)
            moveTo(4f, 17f)
            lineTo(14f, 17f)
            moveTo(18f, 12f)
            lineTo(21f, 14.5f)
            lineTo(18f, 17f)
        }
    }.build()
}

internal val TrackShareIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "TrackShare",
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

internal val TrackDislikeIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "TrackDislike",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(12f, 20f)
            curveTo(12f, 20f, 4f, 14.8f, 4f, 9.2f)
            curveTo(4f, 6.4f, 6.2f, 4.5f, 8.7f, 4.5f)
            curveTo(10.3f, 4.5f, 11.4f, 5.4f, 12f, 6.5f)
            curveTo(12.6f, 5.4f, 13.7f, 4.5f, 15.3f, 4.5f)
            curveTo(17.8f, 4.5f, 20f, 6.4f, 20f, 9.2f)
            curveTo(20f, 14.8f, 12f, 20f, 12f, 20f)
            close()
            moveTo(12.8f, 8.5f)
            lineTo(10.8f, 12.2f)
            lineTo(13.2f, 13.6f)
            lineTo(11.3f, 17f)
        }
    }.build()
}

internal val TrackInfoIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "TrackInfo",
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
            arcTo(9f, 9f, 0f, true, true, 11.99f, 3f)
            close()
            moveTo(12f, 11f)
            lineTo(12f, 16.5f)
        }
        path(
            fill = SolidColor(Color.Black),
            pathFillType = PathFillType.NonZero,
        ) {
            moveTo(12f, 7.1f)
            arcTo(1.1f, 1.1f, 0f, true, true, 11.99f, 7.1f)
            close()
        }
    }.build()
}

internal val TrackTrashIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "TrackTrash",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(4f, 6.5f)
            lineTo(20f, 6.5f)
            moveTo(9.5f, 6.5f)
            lineTo(9.5f, 4.3f)
            lineTo(14.5f, 4.3f)
            lineTo(14.5f, 6.5f)
            moveTo(6.5f, 6.5f)
            lineTo(7.4f, 19.2f)
            arcTo(1.5f, 1.5f, 0f, false, false, 8.9f, 20.6f)
            lineTo(15.1f, 20.6f)
            arcTo(1.5f, 1.5f, 0f, false, false, 16.6f, 19.2f)
            lineTo(17.5f, 6.5f)
            moveTo(10.3f, 10.2f)
            lineTo(10.3f, 16.8f)
            moveTo(13.7f, 10.2f)
            lineTo(13.7f, 16.8f)
        }
    }.build()
}
