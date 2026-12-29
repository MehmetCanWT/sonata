/*
 * Sleek frosted translucent Audio Output sheet for Sonata Android.
 *
 * Shows the active phone output device, Google Cast (via SonataPlatformBridge),
 * live AudioManager media volume slider, and live Audio Pipeline summary card opening AudioPipelineModal.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sonata.android.AudioOutputDeviceInfo
import dev.sonata.android.LocalReduceAnimation
import dev.sonata.android.OutputDeviceKind
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.AudioPipelineInfo
import dev.sonata.android.data.SonataPlatformBridgeHolder
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.ThinSlider
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.SonataMotion
import dev.sonata.android.ui.theme.SonataRadioWavesIcon
import kotlin.math.roundToInt

private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"

/**
 * Sleek frosted translucent bottom sheet for selecting audio output routes, adjusting media
 * volume, browsing Google Cast sessions, and inspecting the live Audio Pipeline.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioOutputSheet(
    userDisplayName: String,
    activeOutputDevice: AudioOutputDeviceInfo,
    audioPipelineInfo: AudioPipelineInfo,
    appLanguage: AppLanguage = AppLanguage.SYSTEM,
    onOpenAudioPipeline: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val themeTokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val outStrings = strings.audioOutput
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val platformBridge = remember(context) {
        SonataPlatformBridgeHolder.getOrCreate(context)
    }
    val castState by platformBridge.castState.collectAsStateWithLifecycle()

    val isCastActive = castState.activeSession?.isConnected == true
    val isLocalActive = !isCastActive

    var castSectionExpanded by remember {
        mutableStateOf(isCastActive || castState.routes.isNotEmpty())
    }

    DisposableEffect(platformBridge, castSectionExpanded) {
        if (platformBridge.isCastSupported && castSectionExpanded) {
            platformBridge.startCastDiscovery()
        }
        onDispose {
            if (platformBridge.isCastSupported) {
                platformBridge.stopCastDiscovery()
            }
        }
    }

    // Theme-adapted frosted translucent sheet surface (never hardcoded pitch black)
    val sheetSurface = remember(themeTokens) {
        if (themeTokens.isDark) {
            lerp(themeTokens.eclipseSurface, themeTokens.eclipseCard, 0.45f).copy(alpha = 0.94f)
        } else {
            lerp(themeTokens.eclipseSurface, Color.White, 0.35f).copy(alpha = 0.95f)
        }
    }
    val cardBg = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.085f else 0.055f)
    val activeCardBg = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.13f else 0.09f)
    val cardBorder = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.12f else 0.09f)
    val activeAccent = themeTokens.petalLavender
    val iconCircleBg = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.11f else 0.08f)
    val cardShape = RoundedCornerShape(20.dp)

    // System AudioManager volume tracking + live hardware rocker sync
    val audioManager = remember(context) {
        runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
    }
    val maxMusicVol = remember(audioManager) {
        (audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
    }
    var localVolumeFraction by remember(audioManager, maxMusicVol) {
        val current = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: maxMusicVol
        mutableFloatStateOf((current.toFloat() / maxMusicVol.toFloat()).coerceIn(0f, 1f))
    }
    var isDraggingVolume by remember { mutableStateOf(false) }

    DisposableEffect(context, audioManager, maxMusicVol) {
        if (audioManager == null) return@DisposableEffect onDispose {}
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (!isDraggingVolume) {
                    val vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    localVolumeFraction = (vol.toFloat() / maxMusicVol.toFloat()).coerceIn(0f, 1f)
                }
            }
        }
        val filter = IntentFilter(ACTION_VOLUME_CHANGED)
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose {
            dev.sonata.android.data.runCatchingUnit { context.unregisterReceiver(receiver) }
        }
    }

    val remoteCastVol = castState.activeSession?.volume?.coerceIn(0f, 1f)
    var sliderFraction by remember { mutableFloatStateOf(localVolumeFraction) }
    LaunchedEffect(localVolumeFraction, remoteCastVol, isCastActive) {
        if (!isDraggingVolume) {
            sliderFraction = if (isCastActive && remoteCastVol != null) {
                remoteCastVol
            } else {
                localVolumeFraction
            }
        }
    }

    fun applyVolumeFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        sliderFraction = clamped
        if (isCastActive) {
            platformBridge.setCastVolume(clamped)
        } else if (audioManager != null) {
            val targetStep = (clamped * maxMusicVol).roundToInt().coerceIn(0, maxMusicVol)
            val currentStep = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (targetStep != currentStep) {
                dev.sonata.android.data.runCatchingUnit {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetStep, 0)
                }
            }
            localVolumeFraction = clamped
        }
    }

    val cleanUserName = userDisplayName.trim()
    val phoneTitle = if (cleanUserName.isNotEmpty()) {
        outStrings.usersPhone(cleanUserName)
    } else {
        outStrings.thisPhoneFallback
    }
    val phoneSubtitle = when {
        !isLocalActive -> outStrings.tapToPlayHere
        activeOutputDevice.kind != OutputDeviceKind.SPEAKER && activeOutputDevice.label.isNotBlank() ->
            "${outStrings.playingHere} · ${activeOutputDevice.label}"
        else -> outStrings.playingHere
    }

    val pipelineSummaryText = if (audioPipelineInfo.sampleRateHz > 0) {
        val bits = audioPipelineInfo.bitDepthBits.takeIf { it > 0 }
            ?: dev.sonata.android.data.pcmEncodingToBitDepth(audioPipelineInfo.decoderOutputEncoding).takeIf { it > 0 }
            ?: 16
        outStrings.pcmSummary(bits, audioPipelineInfo.sampleRateLabel)
    } else {
        strings.pipelineSourceIdle
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetSurface,
        contentColor = themeTokens.onSurfacePrimary,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .width(38.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(themeTokens.onSurfacePrimary.copy(alpha = 0.26f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = outStrings.title,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                ),
                color = themeTokens.onSurfacePrimary,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )

            // Card 1: Current Device ("<DisplayName>’s Phone")
            val reduceAnimation = LocalReduceAnimation.current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(if (isLocalActive) activeCardBg else cardBg)
                    .border(
                        width = 0.5.dp,
                        color = if (isLocalActive) activeAccent.copy(alpha = 0.40f) else cardBorder,
                        shape = cardShape,
                    )
                    .clickable(enabled = !isLocalActive) {
                        if (isCastActive) platformBridge.disconnectCastSession()
                    }
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(
                            if (isLocalActive) activeAccent.copy(alpha = 0.16f) else iconCircleBg,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SmartphoneGlyph,
                        contentDescription = null,
                        tint = if (isLocalActive) activeAccent else themeTokens.onSurfacePrimary,
                        modifier = Modifier.size(21.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = phoneTitle,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = themeTokens.onSurfacePrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = phoneSubtitle,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                        color = if (isLocalActive) activeAccent.copy(alpha = 0.88f) else themeTokens.onSurfaceSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (isLocalActive) {
                    ActiveCheckBadge(accent = activeAccent)
                }
            }

            // Card 2: Google Cast (shown when Cast is supported on this build)
            if (platformBridge.isCastSupported) {
            val castCardSubtitle = if (isCastActive) {
                outStrings.castingTo(castState.activeSession?.deviceName.orEmpty())
            } else {
                outStrings.castDevicesTitle
            }
            val chevronRotation by animateFloatAsState(
                targetValue = if (castSectionExpanded) 90f else 0f,
                animationSpec = SonataMotion.snappySpec(reduceAnimation),
                label = "castChevronRotation",
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(if (isCastActive) activeCardBg else cardBg)
                    .border(
                        width = 0.5.dp,
                        color = if (isCastActive) {
                            activeAccent.copy(alpha = 0.40f)
                        } else {
                            cardBorder
                        },
                        shape = cardShape,
                    ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            castSectionExpanded = !castSectionExpanded
                        }
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(
                                if (isCastActive) {
                                    activeAccent.copy(alpha = 0.16f)
                                } else {
                                    iconCircleBg
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = CastGlyph,
                            contentDescription = null,
                            tint = if (isCastActive) activeAccent else themeTokens.onSurfacePrimary,
                            modifier = Modifier.size(21.dp),
                        )
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = outStrings.castDevicesTitle,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = themeTokens.onSurfacePrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = castCardSubtitle,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                            color = if (isCastActive) {
                                activeAccent.copy(alpha = 0.88f)
                            } else {
                                themeTokens.onSurfaceSecondary
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Icon(
                        imageVector = SonataIcons.ChevronRight,
                        contentDescription = null,
                        tint = themeTokens.onSurfaceSecondary,
                        modifier = Modifier
                            .size(18.dp)
                            .graphicsLayer { rotationZ = chevronRotation },
                    )
                }

                AnimatedVisibility(
                    visible = castSectionExpanded,
                    enter = expandVertically(SonataMotion.standardSpec(reduceAnimation)) +
                        fadeIn(SonataMotion.snappySpec(reduceAnimation)),
                    exit = shrinkVertically(SonataMotion.snappySpec(reduceAnimation)) +
                        fadeOut(SonataMotion.snappySpec(reduceAnimation)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HorizontalDivider(
                            color = cardBorder,
                            thickness = 0.5.dp,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = outStrings.castDevicesTitle,
                                style = MaterialTheme.typography.labelMedium,
                                color = themeTokens.onSurfaceSecondary,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (castState.isDiscovering) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(13.dp),
                                    strokeWidth = 1.8.dp,
                                    color = activeAccent,
                                )
                            }
                        }

                        if (castState.routes.isEmpty()) {
                            Text(
                                text = if (castState.isDiscovering) {
                                    outStrings.castScanning
                                } else {
                                    outStrings.castNoDevices
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = themeTokens.onSurfaceSecondary,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        } else {
                            castState.routes.forEach { route ->
                                val routeActive = route.isSelected ||
                                    castState.activeSession?.routeId == route.id
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            if (routeActive) {
                                                activeAccent.copy(alpha = 0.12f)
                                            } else {
                                                themeTokens.onSurfacePrimary.copy(alpha = 0.04f)
                                            },
                                        )
                                        .clickable {
                                            if (routeActive) {
                                                platformBridge.disconnectCastSession()
                                            } else {
                                                platformBridge.selectCastRoute(route.id)
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = CastGlyph,
                                        contentDescription = null,
                                        tint = if (routeActive) activeAccent else themeTokens.onSurfaceSecondary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = route.name,
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontWeight = if (routeActive) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                            color = themeTokens.onSurfacePrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (route.description.isNotBlank()) {
                                            Text(
                                                text = route.description,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = themeTokens.onSurfaceSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    when {
                                        route.isConnecting -> CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = activeAccent,
                                        )
                                        routeActive -> ActiveCheckBadge(accent = activeAccent)
                                    }
                                }
                            }
                        }

                        if (isCastActive) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(themeTokens.onSurfacePrimary.copy(alpha = 0.05f))
                                    .clickable { platformBridge.disconnectCastSession() }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = outStrings.castDisconnect,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = themeTokens.onSurfacePrimary,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
            }

            // Card 3: Sleek Horizontal Media Volume Slider Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(cardBg)
                    .border(0.5.dp, cardBorder, cardShape)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                var lastNonZeroFraction by remember {
                    mutableFloatStateOf(if (sliderFraction > 0.05f) sliderFraction else 0.5f)
                }
                LaunchedEffect(sliderFraction) {
                    if (sliderFraction > 0.02f) lastNonZeroFraction = sliderFraction
                }
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable {
                            if (sliderFraction > 0.01f) {
                                applyVolumeFraction(0f)
                            } else {
                                applyVolumeFraction(lastNonZeroFraction.coerceAtLeast(0.25f))
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (sliderFraction <= 0.01f) SpeakerMutedGlyph else SpeakerGlyph,
                        contentDescription = outStrings.volumeLabel,
                        tint = themeTokens.onSurfacePrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }

                ThinSlider(
                    value = sliderFraction,
                    onValueChange = { frac ->
                        isDraggingVolume = true
                        applyVolumeFraction(frac)
                    },
                    onValueChangeFinished = {
                        isDraggingVolume = false
                    },
                    idleHeight = 7.dp,
                    activeHeight = 12.dp,
                    activeColor = activeAccent,
                    inactiveColor = themeTokens.onSurfacePrimary.copy(alpha = 0.16f),
                    modifier = Modifier.weight(1f),
                )

                Text(
                    text = "${(sliderFraction * 100f).roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFeatureSettings = "tnum",
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = themeTokens.onSurfaceSecondary,
                )
            }

            // Card 4: Audio Pipeline Summary Card -> opens AudioPipelineModal
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(cardBg)
                    .border(0.5.dp, cardBorder, cardShape)
                    .clickable {
                        onDismiss()
                        onOpenAudioPipeline()
                    }
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(iconCircleBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.GraphicEq,
                        contentDescription = null,
                        tint = themeTokens.onSurfacePrimary,
                        modifier = Modifier.size(21.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = strings.audioPipeline,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = themeTokens.onSurfacePrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = pipelineSummaryText,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                        color = themeTokens.onSurfaceSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Icon(
                    imageVector = SonataIcons.ChevronRight,
                    contentDescription = null,
                    tint = themeTokens.onSurfaceSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}

@Composable
private fun ActiveCheckBadge(accent: Color) {
    val fg = if (accent.luminance() > 0.5f) BasicPalette.OnLuminousCyan else Color.White
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(accent),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = SonataIcons.Check,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(13.dp),
        )
    }
}

private val SmartphoneGlyph: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "AudioOutputSmartphone",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        val stroke = SolidColor(Color.Black)
        path(
            stroke = stroke,
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(7.5f, 3.2f)
            lineTo(16.5f, 3.2f)
            quadTo(18.2f, 3.2f, 18.2f, 4.9f)
            lineTo(18.2f, 19.1f)
            quadTo(18.2f, 20.8f, 16.5f, 20.8f)
            lineTo(7.5f, 20.8f)
            quadTo(5.8f, 20.8f, 5.8f, 19.1f)
            lineTo(5.8f, 4.9f)
            quadTo(5.8f, 3.2f, 7.5f, 3.2f)
            close()
            moveTo(10.6f, 17.6f)
            lineTo(13.4f, 17.6f)
        }
    }.build()
}

private val CastGlyph: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "AudioOutputCast",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        val stroke = SolidColor(Color.Black)
        path(
            stroke = stroke,
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(3.5f, 8.2f)
            verticalLineTo(6.2f)
            quadTo(3.5f, 4.5f, 5.2f, 4.5f)
            horizontalLineTo(18.8f)
            quadTo(20.5f, 4.5f, 20.5f, 6.2f)
            verticalLineTo(17.8f)
            quadTo(20.5f, 19.5f, 18.8f, 19.5f)
            horizontalLineTo(15.0f)
            moveTo(3.5f, 12.2f)
            arcTo(7.3f, 7.3f, 0f, isMoreThanHalf = false, isPositiveArc = true, 10.8f, 19.5f)
            moveTo(3.5f, 15.8f)
            arcTo(3.7f, 3.7f, 0f, isMoreThanHalf = false, isPositiveArc = true, 7.2f, 19.5f)
        }
        path(fill = stroke) {
            moveTo(3.6f, 19.4f)
            arcToRelative(1.1f, 1.1f, 0f, true, true, 0.01f, 0f)
            close()
        }
    }.build()
}

private val SpeakerGlyph: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "AudioOutputSpeaker",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        val stroke = SolidColor(Color.Black)
        path(
            stroke = stroke,
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(4.2f, 9.5f)
            horizontalLineTo(7.8f)
            lineTo(12.6f, 5.5f)
            verticalLineTo(18.5f)
            lineTo(7.8f, 14.5f)
            horizontalLineTo(4.2f)
            close()
            moveTo(15.6f, 9.2f)
            arcTo(4.2f, 4.2f, 0f, isMoreThanHalf = false, isPositiveArc = true, 15.6f, 14.8f)
            moveTo(18.2f, 6.8f)
            arcTo(7.4f, 7.4f, 0f, isMoreThanHalf = false, isPositiveArc = true, 18.2f, 17.2f)
        }
    }.build()
}

private val SpeakerMutedGlyph: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "AudioOutputSpeakerMuted",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        val stroke = SolidColor(Color.Black)
        path(
            stroke = stroke,
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(4.2f, 9.5f)
            horizontalLineTo(7.8f)
            lineTo(12.6f, 5.5f)
            verticalLineTo(18.5f)
            lineTo(7.8f, 14.5f)
            horizontalLineTo(4.2f)
            close()
            moveTo(16.2f, 9.5f)
            lineTo(20.2f, 14.5f)
            moveTo(20.2f, 9.5f)
            lineTo(16.2f, 14.5f)
        }
    }.build()
}
