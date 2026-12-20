/*
 * Clean-room Sonata Now Playing options popover menu.
 *
 * Replaces cluttered bottom-bar chips on the full-screen player with a crisp
 * floating popover containing quick top actions (Like, Add to Playlist, Share)
 * and grouped playback, download, audio pipeline, timer, lyrics timing/translation,
 * and navigation actions.
 */
package dev.sonata.android.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.LocalAppBackdrop
import dev.sonata.android.LocalGlassDarkSurface
import dev.sonata.android.backdrop.Backdrop
import dev.sonata.android.ensureContrastInk
import dev.sonata.android.glassMenuDividerColor
import dev.sonata.android.glassMenuPrimaryInk
import dev.sonata.android.glassMenuSecondaryInk
import dev.sonata.android.isGlassDarkSurface
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.nowPlayingAccent
import dev.sonata.android.ui.components.TrackInfoIcon
import dev.sonata.android.ui.components.TrackMenuRow
import dev.sonata.android.ui.components.TrackMenuSectionDivider
import dev.sonata.android.ui.components.TrackPlayNextIcon
import dev.sonata.android.ui.components.TrackPlaylistAddIcon
import dev.sonata.android.ui.components.TrackQuickTile
import dev.sonata.android.ui.components.TrackShareIcon
import dev.sonata.android.ui.components.TrackTrashIcon
import dev.sonata.android.ui.components.menuCardShape
import dev.sonata.android.ui.components.menuRowShape
import dev.sonata.android.ui.components.sonataMenuSurface
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.SonataRadioWavesIcon
import uniffi.sonata_android.AndroidTrack
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Floating Liquid Glass options menu for [NowPlayingScreen], triggered from the player `⋯` button.
 * Renders with NO black background dimming overlay so the underlying album cover / animated
 * Canvas refracts through the menu via [backdrop].
 */
@Composable
fun NowPlayingOptionsMenu(
    visible: Boolean,
    track: AndroidTrack,
    isLiked: Boolean,
    isDownloaded: Boolean,
    activeDownload: ActiveDownload? = null,
    sleepTimerRemainingMinutes: Int? = null,
    lyricOffsetMs: Long = 0L,
    romanizationEnabled: Boolean = false,
    translationEnabled: Boolean = false,
    pipelineSummary: String? = null,
    connectDeviceName: String? = null,
    activeLyricFontName: String? = null,
    appLanguage: AppLanguage = AppLanguage.SYSTEM,
    backdrop: Backdrop? = null,
    forceDarkGlass: Boolean = true,
    onDismiss: () -> Unit,
    onOpenConnectDevices: () -> Unit = {},
    onToggleLike: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onShareInApp: () -> Unit,
    onOpenAudioControls: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onOpenEqualizerStudio: () -> Unit = dev.sonata.android.LocalNowPlayingExtras.current.onOpenEqualizerStudio,
    onDownloadTrack: () -> Unit,
    onRemoveDownload: () -> Unit = {},
    onOpenSleepTimer: () -> Unit,
    onStepLyricOffsetMs: (Long) -> Unit,
    onResetLyricOffset: () -> Unit = {},
    onToggleRomanization: () -> Unit,
    onToggleTranslation: () -> Unit,
    onOpenLyricsFontPicker: () -> Unit = {},
    onStartRadio: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onOpenAlbum: () -> Unit,
    onOpenArtist: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (visible) {
        BackHandler(onBack = onDismiss)
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + scaleIn(
            initialScale = 0.92f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMediumLow,
            ),
            transformOrigin = TransformOrigin(0.92f, 0.14f),
        ),
        exit = fadeOut() + scaleOut(
            targetScale = 0.92f,
            transformOrigin = TransformOrigin(0.92f, 0.14f),
        ),
        modifier = modifier.fillMaxSize(),
    ) {
        val targetBackdrop = backdrop ?: LocalAppBackdrop.current
        val outsideInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Transparent)
                .clickable(
                    interactionSource = outsideInteraction,
                    indication = null,
                    onClick = onDismiss,
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 18.dp, top = 56.dp, bottom = 20.dp),
            contentAlignment = Alignment.TopEnd,
        ) {
            CompositionLocalProvider(
                LocalAppBackdrop provides targetBackdrop,
                LocalGlassDarkSurface provides forceDarkGlass,
            ) {
            val themeTokens = LocalLunariaColors.current
            val menuPrimaryInk = glassMenuPrimaryInk(forceDarkGlass)
            val menuShape = remember(themeTokens.designTheme) {
                menuCardShape(themeTokens.designTheme)
            }
            val cardModifier = Modifier
                .widthIn(min = 280.dp, max = 316.dp)
                .sonataMenuSurface(shape = menuShape, elevation = 24.dp)

            // Consume clicks inside the card so tapping non-interactive gaps doesn't dismiss
            val cardInteraction = remember { MutableInteractionSource() }
            Column(
                modifier = cardModifier
                    .clickable(
                        interactionSource = cardInteraction,
                        indication = null,
                        onClick = {},
                    )
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 12.dp),
            ) {
                val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                val darkGlass = isGlassDarkSurface(forceDarkGlass)
                val rawAccent = if (darkGlass) nowPlayingAccent() else themeTokens.petalLavender
                val menuAccent = ensureContrastInk(rawAccent, onDarkSurface = darkGlass)
                val connectActiveColor = ensureContrastInk(Color(0xFF34C759), onDarkSurface = darkGlass)
                val likeTint = when {
                    !isLiked -> menuPrimaryInk
                    else -> menuAccent
                }
                // Top 3-button quick strip: Like, Add to Playlist, Share (strictly in-app)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QuickTopTile(
                        icon = if (isLiked) SonataIcons.HeartFilled else SonataIcons.Heart,
                        label = if (isLiked) strings.saved else strings.like,
                        tint = likeTint,
                        active = isLiked,
                        onClick = {
                            onToggleLike()
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f),
                    )
                    QuickTopTile(
                        icon = TrackPlaylistAddIcon,
                        label = strings.playlistLabel,
                        tint = menuPrimaryInk,
                        onClick = {
                            onDismiss()
                            onAddToPlaylist()
                        },
                        modifier = Modifier.weight(1f),
                    )
                    QuickTopTile(
                        icon = TrackShareIcon,
                        label = strings.share,
                        tint = menuPrimaryInk,
                        onClick = {
                            onDismiss()
                            onShareInApp()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }

                Spacer(Modifier.height(6.dp))
                TrackMenuSectionDivider(horizontalInset = 6.dp)

                val eco = remember(appLanguage) { ecosystemStrings(appLanguage) }
                // Connect Devices
                PopoverActionRow(
                    icon = SonataIcons.Wifi,
                    title = eco.connectDevicesTitle,
                    subtitle = connectDeviceName?.let { eco.connectPlayingOn(it) } ?: eco.connectThisPhone,
                    tint = if (connectDeviceName != null) connectActiveColor else menuPrimaryInk,
                    onClick = {
                        onDismiss()
                        onOpenConnectDevices()
                    },
                )

                // Audio Controls, Equalizer Studio & Audio Pipeline
                PopoverActionRow(
                    icon = SonataIcons.GraphicEq,
                    title = strings.audioControls,
                    subtitle = strings.audioPipelineSubtitle,
                    onClick = {
                        onDismiss()
                        onOpenAudioControls()
                    },
                )
                PopoverActionRow(
                    icon = SonataIcons.Tune,
                    title = strings.eqStudioTitle,
                    onClick = {
                        onDismiss()
                        onOpenEqualizerStudio()
                    },
                )
                PopoverActionRow(
                    icon = TrackInfoIcon,
                    title = strings.audioPipeline,
                    subtitle = pipelineSummary,
                    onClick = {
                        onDismiss()
                        onOpenAudioPipeline()
                    },
                )

                TrackMenuSectionDivider(horizontalInset = 6.dp)

                // Download / Remove Download (mutually exclusive)
                when {
                    activeDownload != null -> {
                        PopoverActionRow(
                            icon = SonataIcons.Download,
                            title = strings.download,
                            subtitle = "${(activeDownload.progress * 100f).roundToInt()}%",
                            tint = menuAccent,
                            onClick = { onDismiss() },
                        )
                    }
                    isDownloaded -> {
                        PopoverActionRow(
                            icon = TrackTrashIcon,
                            title = strings.removeDownload,
                            subtitle = strings.downloaded,
                            isDestructive = true,
                            onClick = {
                                onRemoveDownload()
                                onDismiss()
                            },
                        )
                    }
                    else -> {
                        PopoverActionRow(
                            icon = SonataIcons.Download,
                            title = strings.download,
                            onClick = {
                                onDownloadTrack()
                                onDismiss()
                            },
                        )
                    }
                }

                // Sleep Timer
                PopoverActionRow(
                    icon = SonataIcons.History,
                    title = strings.sleepTimer,
                    subtitle = sleepTimerRemainingMinutes?.let { strings.sleepMinutesRemaining(it) } ?: strings.sleepOff,
                    tint = if (sleepTimerRemainingMinutes != null) menuAccent else menuPrimaryInk,
                    onClick = {
                        onDismiss()
                        onOpenSleepTimer()
                    },
                )

                TrackMenuSectionDivider(horizontalInset = 6.dp)

                // Lyrics Timing Offset (-5.0s .. +5.0s)
                LyricsOffsetStepperRow(
                    offsetMs = lyricOffsetMs,
                    onStep = onStepLyricOffsetMs,
                    onReset = onResetLyricOffset,
                )

                // Romanize Lyrics toggle
                PopoverSwitchRow(
                    icon = SonataIcons.LyricsQuote,
                    title = strings.romanizeLyrics,
                    checked = romanizationEnabled,
                    onCheckedChange = { onToggleRomanization() },
                )

                // Translate Lyrics toggle
                PopoverSwitchRow(
                    icon = SonataIcons.Sparkles,
                    title = strings.translateLyrics,
                    checked = translationEnabled,
                    onCheckedChange = { onToggleTranslation() },
                )

                // Custom Lyrics Font picker
                PopoverActionRow(
                    icon = SonataIcons.LyricsQuote,
                    title = strings.fontPicker.title,
                    subtitle = activeLyricFontName?.takeIf { it.isNotBlank() },
                    onClick = {
                        onDismiss()
                        onOpenLyricsFontPicker()
                    },
                )

                TrackMenuSectionDivider(horizontalInset = 6.dp)

                // Queue & Radio actions
                PopoverActionRow(
                    icon = SonataRadioWavesIcon,
                    title = strings.startRadio,
                    onClick = {
                        onDismiss()
                        onStartRadio()
                    },
                )
                PopoverActionRow(
                    icon = TrackPlayNextIcon,
                    title = strings.playNext,
                    onClick = {
                        onDismiss()
                        onPlayNext()
                    },
                )
                PopoverActionRow(
                    icon = SonataIcons.Queue,
                    title = strings.addToQueue,
                    onClick = {
                        onDismiss()
                        onAddToQueue()
                    },
                )

                TrackMenuSectionDivider(horizontalInset = 6.dp)

                // In-app Navigation
                PopoverActionRow(
                    icon = SonataIcons.MusicNote,
                    title = strings.openAlbum,
                    subtitle = track.album?.takeIf { it.isNotBlank() } ?: track.title,
                    onClick = {
                        onDismiss()
                        onOpenAlbum()
                    },
                )
                if (track.artist.isNotBlank()) {
                    PopoverActionRow(
                        icon = SonataIcons.Person,
                        title = strings.goToArtist,
                        subtitle = track.artist,
                        onClick = {
                            onDismiss()
                            onOpenArtist()
                        },
                    )
                }
            }
            }
        }
    }
}

@Composable
private fun QuickTopTile(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    TrackQuickTile(
        icon = icon,
        label = label,
        tint = tint,
        active = active,
        onClick = onClick,
        modifier = modifier,
        verticalPadding = 10.dp,
        horizontalPadding = 6.dp,
    )
}

@Composable
private fun PopoverActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    tint: Color = LocalLunariaColors.current.onSurfacePrimary,
    isDestructive: Boolean = false,
    onClick: () -> Unit,
) {
    val designTheme = LocalLunariaColors.current.designTheme
    val radius = when (designTheme) {
        DesignTheme.MATERIAL_3 -> 14.dp
        DesignTheme.CRIMSON_RELIQUARY -> 10.dp
        DesignTheme.BASIC -> 12.dp
    }
    TrackMenuRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        tint = tint,
        isDestructive = isDestructive,
        onClick = onClick,
        cornerRadius = radius,
        horizontalPadding = 10.dp,
        verticalPadding = 9.dp,
    )
}

@Composable
private fun PopoverSwitchRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val themeTokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val darkGlass = isGlassDarkSurface()
    val primaryInk = glassMenuPrimaryInk()
    val menuAccent = ensureContrastInk(
        accent = if (darkGlass) nowPlayingAccent() else themeTokens.petalLavender,
        onDarkSurface = darkGlass,
    )
    val rowShape = remember(themeTokens.designTheme) { menuRowShape(themeTokens.designTheme) }
    val checkedTrack = when (themeTokens.designTheme) {
        DesignTheme.MATERIAL_3 -> ensureContrastInk(scheme.primary, onDarkSurface = darkGlass)
        DesignTheme.CRIMSON_RELIQUARY -> menuAccent
        DesignTheme.BASIC -> if (darkGlass) Color.White else Color(0xFF101014)
    }
    val checkedThumb = if (darkGlass) Color(0xFF141118) else Color.White
    val uncheckedThumb = if (darkGlass) Color.White.copy(alpha = 0.88f) else Color(0xFF101014).copy(alpha = 0.72f)
    val uncheckedTrack = if (darkGlass) Color.White.copy(alpha = 0.20f) else Color.Black.copy(alpha = 0.14f)
    val uncheckedBorder = glassMenuDividerColor()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(rowShape)
            .clickable {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCheckedChange(!checked)
            }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(22.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (checked) checkedTrack else primaryInk,
                modifier = Modifier.size(19.5.dp),
            )
        }
        Spacer(Modifier.width(13.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = primaryInk,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Switch(
            checked = checked,
            onCheckedChange = { next ->
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCheckedChange(next)
            },
            colors = SwitchDefaults.colors(
                checkedThumbColor = checkedThumb,
                checkedTrackColor = checkedTrack,
                uncheckedThumbColor = uncheckedThumb,
                uncheckedTrackColor = uncheckedTrack,
                uncheckedBorderColor = uncheckedBorder,
            ),
        )
    }
}

internal const val MIN_TRACK_LYRIC_OFFSET_MS = -5_000L
internal const val MAX_TRACK_LYRIC_OFFSET_MS = 5_000L
internal const val TRACK_LYRIC_OFFSET_STEP_MS = 100L

internal fun trackLyricOffsetStorageKey(trackId: String, videoMode: Boolean): String =
    if (videoMode) "$trackId:video" else trackId

internal fun stepTrackLyricOffsetMs(currentMs: Long, deltaMs: Long): Long =
    (currentMs + deltaMs).coerceIn(MIN_TRACK_LYRIC_OFFSET_MS, MAX_TRACK_LYRIC_OFFSET_MS)

internal fun formatLyricOffsetLabel(offsetMs: Long): String = when {
    offsetMs == 0L -> "0.0s"
    offsetMs % 100L == 0L -> String.format(Locale.US, "%+.1fs", offsetMs / 1000.0)
    else -> String.format(Locale.US, "%+.2fs", offsetMs / 1000.0)
}

@Composable
private fun LyricsOffsetStepperRow(
    offsetMs: Long,
    onStep: (Long) -> Unit,
    onReset: () -> Unit,
) {
    val themeTokens = LocalLunariaColors.current
    val haptics = LocalHapticFeedback.current
    val darkGlass = isGlassDarkSurface()
    val primaryInk = glassMenuPrimaryInk()
    val secondaryInk = glassMenuSecondaryInk()
    val menuAccent = ensureContrastInk(
        accent = if (darkGlass) nowPlayingAccent() else themeTokens.petalLavender,
        onDarkSurface = darkGlass,
    )
    val formatted = remember(offsetMs) { formatLyricOffsetLabel(offsetMs) }
    val stepFill = if (darkGlass) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.08f)
    val stepBorder = glassMenuDividerColor()
    val canDecrease = offsetMs > MIN_TRACK_LYRIC_OFFSET_MS
    val canIncrease = offsetMs < MAX_TRACK_LYRIC_OFFSET_MS
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(22.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = SonataIcons.LyricsQuote,
                contentDescription = null,
                tint = if (offsetMs != 0L) menuAccent else primaryInk,
                modifier = Modifier.size(19.5.dp),
            )
        }
        Spacer(Modifier.width(11.dp))
        Text(
            text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.lyricsTiming,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 13.5.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = primaryInk,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(6.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(stepFill)
                    .border(0.65.dp, stepBorder, CircleShape)
                    .clickable(enabled = canDecrease) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onStep(-TRACK_LYRIC_OFFSET_STEP_MS)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "−",
                    color = if (canDecrease) primaryInk else secondaryInk.copy(alpha = 0.45f),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (offsetMs != 0L) menuAccent.copy(alpha = if (darkGlass) 0.22f else 0.14f) else Color.Transparent,
                    )
                    .combinedClickable(
                        onClick = {
                            if (offsetMs != 0L) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onReset()
                            }
                        },
                        onLongClick = {
                            if (offsetMs != 0L) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onReset()
                            }
                        },
                    )
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = formatted,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = if (offsetMs != 0L) menuAccent else secondaryInk,
                )
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(stepFill)
                    .border(0.65.dp, stepBorder, CircleShape)
                    .clickable(enabled = canIncrease) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onStep(TRACK_LYRIC_OFFSET_STEP_MS)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+",
                    color = if (canIncrease) primaryInk else secondaryInk.copy(alpha = 0.45f),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}
